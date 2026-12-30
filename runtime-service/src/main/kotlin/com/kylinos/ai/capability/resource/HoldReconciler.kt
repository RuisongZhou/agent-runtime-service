package com.kylinos.ai.capability.resource

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeThreads
import android.os.RemoteException
import com.kylinos.ai.capability.binding.BindOutcome
import com.kylinos.ai.capability.binding.BoundService
import com.kylinos.ai.capability.binding.ServiceBinding
import com.kylinos.ai.capability.binding.ServiceProcesses
import com.kylinos.ai.capability.binding.SyncLane
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.spi.CancelRequest
import com.kylinos.ai.capability.spi.CancelResult
import com.kylinos.ai.capability.spi.ICancelCallback
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Checks holds with the Service that owns them, and only with that Service.
 *
 * A check that keeps failing suspends the exclusive capabilities of the Service. While its process
 * may still run, its holds stay in place: it could be blocked and touch the screen again later. The
 * next binding or release starts over.
 *
 * Once the process has ended, its operations have ended as well. The holds are then released at once
 * if the package was uninstalled. Otherwise the Service has [RuntimeConfig.holdReleaseMillis] to come
 * back and answer. Crashing again does not give it more time.
 */
class HoldReconciler(
    private val registry: HoldRegistry,
    private val threads: RuntimeThreads,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    private val processes: ServiceProcesses,
    private val isInstalled: (packageName: String) -> Boolean,
    private val bindingOf: (serviceId: String) -> ServiceBinding?,
) {
    private class Check(var attempts: Int = 0, val startedNanos: Long = System.nanoTime())

    private val lock = Any()
    private val running = HashMap<HoldOwner, Check>()
    private val suspended = HashMap<HoldOwner, String>()

    /** When the process of a Service was first found to have ended, until the Service answers a check. */
    private val endedNanos = HashMap<HoldOwner, Long>()
    private val markers = AtomicLong()

    /** Reason why the exclusive capabilities of the Service are suspended, or null. */
    fun suspension(serviceId: String): String? = synchronized(lock) {
        suspended.entries.firstOrNull { it.key.serviceId == serviceId }?.value
    }

    private fun suspendedOwners(serviceId: String) = synchronized(lock) { suspended.keys.filter { it.serviceId == serviceId } }

    /** The holds are uncertain: refuse conflicts until the Service has answered. */
    fun checkUncertain(serviceId: String) {
        forgetUnused(serviceId)
        // A suspended Service may have no hold left, and only a successful check lifts the suspension.
        for (owner in registry.ownersOf(serviceId) + suspendedOwners(serviceId)) {
            registry.markUnconfirmed(owner)
            start(owner)
        }
    }

    private fun forgetUnused(serviceId: String) = processes.forgetUnused(serviceId) { owner ->
        bindingOf(serviceId)?.entry?.let(::HoldOwner) == owner || owner in registry.ownersOf(serviceId)
    }

    /** Verifies holds that are probably fine. They only become uncertain if the Service does not answer. */
    fun checkRoutine(serviceId: String) {
        registry.ownersOf(serviceId).forEach(::start)
    }

    /** The Service was bound again or reported a hold, so a check that gave up may succeed now. */
    fun onUpdate(serviceId: String) {
        (registry.ownersOf(serviceId, uncertainOnly = true) + suspendedOwners(serviceId)).forEach(::start)
    }

    /** Starts the time to come back even if an earlier check gave up and no binding is left to report the loss. */
    fun onProcessEnded(serviceId: String) {
        for (owner in registry.ownersOf(serviceId)) {
            if (processes.stateOf(owner) == ServiceProcesses.State.ENDED) {
                registry.markUnconfirmed(owner)
                start(owner)
            }
        }
    }

    private fun start(target: HoldOwner) {
        val owner = if (target.signerDigest == null) {
            bindingOf(target.serviceId)?.let { registry.pinLegacy(target, it.entry) } ?: target
        } else target
        synchronized(lock) {
            if (owner != target) suspended.remove(target)
            if (owner in running) return
            running[owner] = Check()
        }
        telemetry.event("hold_check_started", "service" to owner.serviceId)
        attempt(owner)
    }

    private fun attempt(owner: HoldOwner) {
        val binding = bindingOf(owner.serviceId)?.takeIf { HoldOwner(it.entry) == owner }
        if (binding == null) {
            // Uninstalled, disabled or isolated. Nobody can be asked, but the process may still run.
            if (owner !in registry.ownersOf(owner.serviceId)) finish(owner, null)
            else retry(owner, "the Service is not available", last = true)
            return
        }
        // The last chance has to be a real one, not a refusal because of an earlier failure.
        val last = synchronized(lock) { endedNanos[owner]?.let(::isOver) == true }
        binding.whenBound(evenAfterFailure = last) { outcome ->
            when (outcome) {
                is BindOutcome.Failed -> retry(owner, outcome.message, last && outcome.attempted)
                is BindOutcome.Ready -> {
                    if (bindingOf(owner.serviceId) !== binding) {
                        retry(owner, "the binding was replaced", last)
                        return@whenBound
                    }
                    val since = registry.beginCheck()
                    awaitEarlierRequests(outcome.bound) { received ->
                        if (received) takeSnapshot(owner, binding, outcome.bound, since, last)
                        else retry(owner, "the Service does not handle requests", last)
                    }
                }
            }
        }
    }

    /**
     * getResourceHolds is synchronous and can overtake an invoke that still waits in the Binder queue
     * of the Service, even one of an earlier Runtime process. Its hold would be missing from the
     * snapshot although the operation is about to start. A cancellation without a target is delivered
     * in order, so its answer shows that everything before it has arrived.
     */
    private fun awaitEarlierRequests(bound: BoundService, callback: (Boolean) -> Unit) {
        val answered = AtomicBoolean()
        fun finish(received: Boolean) {
            if (answered.compareAndSet(false, true)) threads.control.execute { callback(received) }
        }
        val id = "$MARKER_PREFIX${markers.incrementAndGet()}"
        val marker = CancelRequest().apply {
            requestId = id
            invocationId = id
            callerId = "runtime"
        }
        val timer = threads.after(config.syncCallTimeoutMillis) { finish(false) }
        try {
            bound.service.cancel(marker, object : ICancelCallback.Stub() {
                override fun onCancelResult(result: CancelResult) {
                    timer.cancel(false)
                    finish(true)
                }
            })
        } catch (e: RemoteException) {
            timer.cancel(false)
            finish(false)
        }
    }

    private fun takeSnapshot(owner: HoldOwner, binding: ServiceBinding, bound: BoundService, since: Long, last: Boolean) {
        fun current() = bindingOf(owner.serviceId) === binding && binding.isCurrent(bound.generation)
        binding.lane.submit({
            check(current())
            bound.service.resourceHolds
        }) { answer ->
            when {
                answer is SyncLane.Outcome.Failed -> retry(owner, answer.reason, last)
                !current() -> retry(owner, "the binding was replaced", last)
                answer is SyncLane.Outcome.Done && answer.value?.ready != true -> retry(owner, "the Service has not finished recovery", last)
                answer is SyncLane.Outcome.Done -> {
                    registry.applySnapshot(bound.entry, bound.generation, answer.value, since)
                    finish(owner, null)
                }
            }
        }
    }

    private fun isOver(sinceNanos: Long) = System.nanoTime() - sinceNanos >= config.holdReleaseMillis * 1_000_000

    /** [last] tells that this attempt began after the time of the Service was over. */
    private fun retry(owner: HoldOwner, reason: String, last: Boolean) {
        // From the first failed attempt on, the holds are no longer known to be accurate.
        val since = registry.markUnconfirmed(owner)
        val uninstalled = try {
            !isInstalled(owner.packageName)
        } catch (error: RuntimeException) {
            telemetry.failure("hold_package_check", error)
            false
        }
        val ended = when (processes.stateOf(owner)) {
            ServiceProcesses.State.RUNNING -> false
            ServiceProcesses.State.ENDED -> true
            // The system ends the processes of a package that it removes.
            ServiceProcesses.State.UNKNOWN -> uninstalled
        }
        val released: Boolean
        val giveUp: Boolean
        synchronized(lock) {
            val check = running[owner] ?: return
            // Only a running process can fail to answer. After a restart it gets all attempts again.
            check.attempts = if (ended) 0 else check.attempts + 1
            released = ended && (uninstalled || isOver(endedNanos.getOrPut(owner) { System.nanoTime() }) && last)
            giveUp = check.attempts >= config.holdCheckAttempts
        }
        when {
            released -> {
                registry.releaseLost(owner, since)
                finish(owner, null)
            }
            giveUp -> finish(owner, reason)
            else -> threads.after(config.holdCheckRetryMillis) { attempt(owner) }
        }
    }

    private fun finish(owner: HoldOwner, failure: String?) {
        val check = synchronized(lock) {
            if (failure == null) {
                suspended.remove(owner)
                endedNanos.remove(owner)
            } else {
                suspended[owner] = failure
            }
            running.remove(owner)
        } ?: return
        if (failure == null) forgetUnused(owner.serviceId)
        telemetry.time("hold_check", System.nanoTime() - check.startedNanos)
        telemetry.event("hold_check_finished", "service" to owner.serviceId, "attempts" to check.attempts + 1, "suspended" to failure)
    }

    fun describe(): List<String> = synchronized(lock) {
        running.keys.map { "checking ${it.serviceId}" } + suspended.map { "suspended ${it.key.serviceId}: ${it.value}" }
    }

    companion object {
        /** Request IDs of cancellations that only mark a position in the queue of the Service. */
        const val MARKER_PREFIX = "runtime:marker-"
    }
}
