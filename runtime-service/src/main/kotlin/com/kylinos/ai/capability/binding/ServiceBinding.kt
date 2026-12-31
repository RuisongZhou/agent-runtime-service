package com.kylinos.ai.capability.binding

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeThreads
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.DescriptorCheck
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.compareWith
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.spi.ICapabilityService
import com.kylinos.ai.capability.spi.IRuntimeControlCallback
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.ServiceHealth
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicLong

/** Opens the platform connection to a Service component. */
interface ServiceBinder {
    interface Listener {
        fun onConnected(service: ICapabilityService, process: ServiceProcess)

        /** The process died, the package changed or the component returned no binder. */
        fun onLost(reason: String)

        /** The process of the latest connection ended. Also reported after the binding was closed. */
        fun onProcessEnded()
    }

    /** Binds the exact component. Returns null when the system refuses. */
    fun bind(entry: CatalogEntry, listener: Listener): AutoCloseable?
}

/** A verified binding. Everything received through it belongs to [generation]. */
class BoundService(
    val entry: CatalogEntry,
    val generation: Long,
    val service: ICapabilityService,
    /** Declared capabilities the running Service does not provide as declared. */
    val missing: Map<Pair<String, ContractVersion>, String>,
    /** Keeps progress and events of the Service in order. */
    val eventLane: Executor,
)

sealed interface BindOutcome {
    data class Ready(val bound: BoundService) : BindOutcome

    /** [attempted] is false when the Service was not even contacted for this request. */
    data class Failed(val code: String, val message: String, val attempted: Boolean = false) : BindOutcome
}

enum class BindingState(val wire: String) { UNBOUND("unbound"), BINDING("binding"), BOUND("bound") }

/**
 * Binding of one catalog entry: unbound, binding or bound. A new generation starts with every bind
 * attempt, and results of older generations are ignored.
 *
 * A Service that nobody uses is unbound again, because only the Runtime can end its own binding, and the system
 * keeps the process for as long as there is one. That is no failure, and the next request binds as usual.
 */
class ServiceBinding(
    val entry: CatalogEntry,
    private val binder: ServiceBinder,
    private val threads: RuntimeThreads,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    private val generations: AtomicLong,
    private val processes: ServiceProcesses,
    private val isInstalled: (CatalogEntry) -> Boolean,
    private val events: Events,
) {
    interface Events {
        /** Creates the callbacks for one generation. Events are handled on [eventLane]. */
        fun callbacks(entry: CatalogEntry, generation: Long, eventLane: Executor): Pair<IRuntimeControlCallback, IRuntimeEventCallback>
        fun onBound(bound: BoundService)

        /** The generation ended. [bound] is false when it never became usable. */
        fun onLost(entry: CatalogEntry, generation: Long, bound: Boolean)

        fun onProcessEnded(serviceId: String)

        /** Whether the Runtime has a call, a subscription or a hold of the Service. */
        fun isUsed(entry: CatalogEntry): Boolean

        /** The installed package is not the validated one. */
        fun onOutdated(entry: CatalogEntry)
        fun onConflict(entry: CatalogEntry, conflict: DescriptorCheck.Conflict)
    }

    val lane = SyncLane(threads, config.syncCallTimeoutMillis)

    private val lock = Any()
    private var state = BindingState.UNBOUND
    private var generation = 0L
    private var connection: AutoCloseable? = null
    private var bound: BoundService? = null
    private var bindTimer: ScheduledFuture<*>? = null
    private val waiters = ArrayList<Waiter>()
    private var failures = 0
    private var retryAtNanos = 0L
    private var closed = false
    private var lastFailure: String? = null
    private var lastHealth: String? = null
    private var healthCheckedAt: Instant? = null

    /** Counts the requests for the binding, so that an idle check notices one that arrives in the meantime. */
    private var uses = 0L
    private var usedNanos = 0L
    private var idleTimer: ScheduledFuture<*>? = null

    // Only for the diagnostics.
    private var usedAt: Instant? = null
    private var work: Work? = null
    private var workSinceNanos = 0L

    /** The latest generation that the system ended, not the Runtime. */
    private var lostGeneration = 0L
    private val processEndsNanos = ArrayDeque<Long>()

    private class Waiter(val wanted: () -> Boolean, val callback: (BindOutcome) -> Unit)

    data class Status(
        val state: BindingState,
        val failure: String?,
        val health: String?,
        val healthCheckedAt: Instant?,
        val missing: Map<Pair<String, ContractVersion>, String>,
        val usedAt: Instant?,
        val work: Work?,
        /** How often the process ended in the last hour while it was in use. */
        val processEnds: Int,
    )

    /**
     * What the Service said about its unfinished work when it was last asked. [millis] is the time between the first
     * and the latest of the answers in a row that named any. What happened before and after them is not known.
     */
    data class Work(val count: Int, val checkedAt: Instant, val millis: Long)

    fun status(): Status = synchronized(lock) {
        val now = System.nanoTime()
        processEndsNanos.removeAll { now - it >= PROCESS_ENDS_NANOS }
        Status(state, if (lane.stuck) "the Service does not answer" else lastFailure,
            lastHealth, healthCheckedAt, bound?.missing.orEmpty(),
            usedAt, work, processEndsNanos.size)
    }

    fun state(): BindingState = synchronized(lock) { state }

    /** Whether callbacks created for [candidate] still speak for the Service. */
    fun isCurrent(candidate: Long): Boolean = synchronized(lock) { state != BindingState.UNBOUND && generation == candidate }

    fun boundOrNull(): BoundService? = synchronized(lock) { bound }

    /**
     * Calls back once with a verified binding or the reason there is none. Binds on demand. With
     * [evenAfterFailure] it tries although an attempt failed a moment ago. Once [wanted] is false for good, others
     * may take the place, which counts as a failure. [wanted] must not block or take locks.
     */
    fun whenBound(evenAfterFailure: Boolean = false, wanted: () -> Boolean = { true }, callback: (BindOutcome) -> Unit) {
        var evicted = emptyList<Waiter>()
        val immediate: BindOutcome? = synchronized(lock) {
            val current = bound
            if (waiters.size >= config.maxBindWaiters) {
                evicted = waiters.filterNot { it.wanted() }
                waiters -= evicted.toSet()
            }
            when {
                closed -> unavailable("the Service was removed or replaced")
                lane.stuck -> unavailable("the Service does not answer")
                current != null -> {
                    markUsed()
                    BindOutcome.Ready(current)
                }
                !evenAfterFailure && state == BindingState.UNBOUND && System.nanoTime() < retryAtNanos -> unavailable("the Service failed to bind recently")
                waiters.size >= config.maxBindWaiters ->
                    BindOutcome.Failed(ErrorCodes.RESOURCE_EXHAUSTED, "too many calls are waiting for the Service to bind")
                else -> {
                    waiters += Waiter(wanted, callback)
                    null
                }
            }
        }
        if (immediate != null) callback(immediate) else startBinding()
        evicted.forEach { it.callback(unavailable("nobody waits for the Service any more")) }
    }

    private fun startBinding() {
        val current: Long
        synchronized(lock) {
            if (state != BindingState.UNBOUND || closed) return
            state = BindingState.BINDING
            generation = generations.incrementAndGet()
            current = generation
            bindTimer = threads.after(config.bindTimeoutMillis) { fail(current, "binding timed out") }
        }
        telemetry.event("binding_started", "service" to entry.serviceId, "generation" to current)
        val started = System.nanoTime()
        if (!runCatching { isInstalled(entry) }.getOrDefault(false)) {
            events.onOutdated(entry)
            fail(current, "the installed package changed")
            return
        }
        val opened = binder.bind(entry, object : ServiceBinder.Listener {
            override fun onConnected(service: ICapabilityService, process: ServiceProcess) {
                processes.onConnected(entry, process)
                verify(current, service, started)
            }

            override fun onLost(reason: String) {
                noteLost(current)
                fail(current, reason)
            }

            override fun onProcessEnded() {
                noteProcessEnd(current)
                events.onProcessEnded(entry.serviceId)
            }
        })
        if (opened == null) {
            fail(current, "the system refused to bind the component")
            return
        }
        val stale = synchronized(lock) {
            if (generation == current && state != BindingState.UNBOUND) {
                connection = opened
                false
            } else true
        }
        if (stale) opened.close()
    }

    private fun verify(current: Long, service: ICapabilityService, startedNanos: Long) {
        val eventLane = threads.serial(threads.events)
        val (control, eventCallback) = events.callbacks(entry, current, eventLane)
        lane.submit({
            if (!isCurrent(current) || !isInstalled(entry)) {
                null
            } else {
                val check = entry.declaration.compareWith(service.describe())
                if (check is DescriptorCheck.Match && isCurrent(current)) service.setRuntimeCallbacks(entry.interfaceVersion, control, eventCallback)
                check
            }
        }) { outcome ->
            if (!isCurrent(current)) return@submit
            when (outcome) {
                is SyncLane.Outcome.Failed -> fail(current, outcome.reason)
                is SyncLane.Outcome.Done -> when (val check = outcome.value) {
                    null -> {
                        // Reported first, so waiting calls see the pending refresh and resolve again.
                        events.onOutdated(entry)
                        fail(current, "the installed package changed")
                    }
                    is DescriptorCheck.Conflict -> {
                        fail(current, check.reason)
                        events.onConflict(entry, check)
                    }
                    is DescriptorCheck.Match -> complete(BoundService(entry, current, service, check.missing, eventLane), startedNanos)
                }
            }
        }
    }

    private fun complete(result: BoundService, startedNanos: Long) {
        val ready = synchronized(lock) {
            if (generation != result.generation || state != BindingState.BINDING) return
            state = BindingState.BOUND
            bound = result
            lastFailure = null
            failures = 0
            retryAtNanos = 0
            bindTimer?.cancel(false)
            markUsed()
            waiters.toList().also { waiters.clear() }
        }
        checkIdleAfter(config.idleReleaseMillis, result)
        telemetry.time("bind_wait", System.nanoTime() - startedNanos)
        telemetry.event("binding_ready", "service" to entry.serviceId, "generation" to result.generation, "interface" to entry.interfaceVersion)
        // Holds of an earlier generation are checked before new calls are dispatched.
        events.onBound(result)
        ready.forEach { it.callback(BindOutcome.Ready(result)) }
    }

    private fun fail(current: Long, reason: String) {
        val wasBound: Boolean
        val dropped: List<Waiter>
        val toClose: AutoCloseable?
        val replaced: Boolean
        synchronized(lock) {
            if (generation != current || state == BindingState.UNBOUND) return
            wasBound = state == BindingState.BOUND
            replaced = closed
            state = BindingState.UNBOUND
            bound = null
            lastFailure = reason
            forgetHealth()
            bindTimer?.cancel(false)
            idleTimer?.cancel(false)
            toClose = connection
            connection = null
            dropped = waiters.toList()
            waiters.clear()
            // The first bind after a crash is immediate. Repeated failures back off.
            if (!wasBound) {
                val delay = config.bindBackoffMinMillis shl failures.coerceAtMost(16)
                retryAtNanos = System.nanoTime() + delay.coerceAtMost(config.bindBackoffMaxMillis) * 1_000_000
                failures++
            }
        }
        toClose?.close()
        telemetry.event("binding_lost", "service" to entry.serviceId, "generation" to current, "bound" to wasBound, "reason" to reason)
        events.onLost(entry, current, wasBound)
        // Whoever waited for a replaced component has not tried the new one.
        dropped.forEach { it.callback(BindOutcome.Failed(ErrorCodes.SERVICE_UNAVAILABLE, reason, attempted = !replaced)) }
    }

    /** Call it with [lock]. */
    private fun markUsed() {
        uses++
        usedNanos = System.nanoTime()
        usedAt = Instant.now()
    }

    /** Call it with [lock]. What was known belongs to the binding that just ended. */
    private fun forgetHealth() {
        lastHealth = null
        healthCheckedAt = null
        work = null
    }

    private fun noteWork(current: BoundService, count: Int) = synchronized(lock) {
        if (bound !== current) return@synchronized
        val now = System.nanoTime()
        if ((work?.count ?: 0) <= 0) workSinceNanos = now
        work = Work(count.coerceAtLeast(0), Instant.now(), (now - workSinceNanos) / 1_000_000)
    }

    private fun noteLost(current: Long) = synchronized(lock) {
        if (generation == current && state != BindingState.UNBOUND) lostGeneration = current
    }

    /**
     * The loss of the connection and the end of the process are reported in any order. Once the Runtime has unbound
     * the Service, the system may end the process at any time, and that is not counted.
     */
    private fun noteProcessEnd(ended: Long) = synchronized(lock) {
        val inUse = generation == ended && state != BindingState.UNBOUND
        if (!inUse && lostGeneration != ended) return@synchronized
        if (processEndsNanos.size == MAX_PROCESS_ENDS) processEndsNanos.removeFirst()
        processEndsNanos.addLast(System.nanoTime())
    }

    private fun checkIdleAfter(millis: Long, current: BoundService) = synchronized(lock) {
        if (bound === current) idleTimer = threads.after(millis) { checkIdle(current) }
    }

    /**
     * A call is listed before it asks for the binding, so it either shows in [Events.isUsed] or changes [uses].
     * The Service is asked last. Only it knows about its jobs and about calls that go on after their deadline.
     */
    private fun checkIdle(current: BoundService) {
        val seen: Long
        val left: Long
        synchronized(lock) {
            if (bound !== current) return
            seen = uses
            left = config.idleReleaseMillis - (System.nanoTime() - usedNanos) / 1_000_000
        }
        if (left > 0) return checkIdleAfter(left, current)
        if (events.isUsed(entry)) return checkIdleAfter(config.idleReleaseMillis, current)
        lane.submit({ current.service.health?.activeWork }) { outcome ->
            // Without an answer there may still be work.
            val work = (outcome as? SyncLane.Outcome.Done)?.value
            if (work != null) noteWork(current, work)
            val idle = work == 0
            if (!idle || !release(current, seen)) checkIdleAfter(config.idleReleaseMillis, current)
        }
    }

    /** Returns false when the binding was used after [seen]. */
    private fun release(current: BoundService, seen: Long): Boolean {
        val toClose = synchronized(lock) {
            if (bound !== current || uses != seen) return false
            state = BindingState.UNBOUND
            bound = null
            forgetHealth()
            connection.also { connection = null }
        }
        toClose?.close()
        telemetry.event("binding_released", "service" to entry.serviceId, "generation" to current.generation)
        return true
    }

    /** Ends the binding for good because the entry left the catalog. */
    fun close(reason: String) {
        val current: Long
        val dropped: List<Waiter>
        synchronized(lock) {
            closed = true
            current = generation
            // Nobody will start binding for calls that arrived just before.
            dropped = if (state == BindingState.UNBOUND) waiters.toList().also { waiters.clear() } else emptyList()
        }
        dropped.forEach { it.callback(unavailable(reason)) }
        fail(current, reason)
    }

    fun health(allowed: () -> Boolean, callback: (SyncLane.Outcome<ServiceHealth>) -> Unit) {
        val current = boundOrNull()
        if (current == null) callback(SyncLane.Outcome.Failed("the Service is not bound"))
        else lane.submit({
            check(isCurrent(current.generation) && allowed())
            current.service.health
        }) { outcome ->
            val health = (outcome as? SyncLane.Outcome.Done)?.value
            synchronized(lock) {
                if (bound === current) {
                    lastHealth = health?.let { wireValueOrNull<HealthStatus>(it.status)?.wire } ?: "unknown"
                    healthCheckedAt = Instant.now()
                }
            }
            if (health != null) noteWork(current, health.activeWork)
            callback(outcome)
        }
    }

    private fun unavailable(message: String) = BindOutcome.Failed(ErrorCodes.SERVICE_UNAVAILABLE, message)

    private companion object {
        const val PROCESS_ENDS_NANOS = 3_600_000_000_000L
        const val MAX_PROCESS_ENDS = 100
    }
}
