package dev.moss.runtime.resource

import dev.moss.runtime.RuntimeConfig
import dev.moss.runtime.RuntimeThreads
import android.os.RemoteException
import dev.moss.runtime.binding.BindOutcome
import dev.moss.runtime.binding.BoundService
import dev.moss.runtime.binding.ServiceBinding
import dev.moss.runtime.binding.ServiceProcesses
import dev.moss.runtime.binding.SyncLane
import dev.moss.runtime.observe.Telemetry
import dev.moss.runtime.spi.CancelRequest
import dev.moss.runtime.spi.CancelResult
import dev.moss.runtime.spi.ICancelCallback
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
 * if the package was uninstalled, or after [RuntimeConfig.holdReleaseMillis] if it does not come back.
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
    private class Check(var attempts: Int = 0, val startedNanos: Long = System.nanoTime()) {
        /** When the check first found that the process had ended. */
        var endedNanos: Long? = null
    }

    private val lock = Any()
    private val running = HashMap<String, Check>()
    private val suspended = HashMap<String, String>()
    private val markers = AtomicLong()

    /** Reason why the exclusive capabilities of the Service are suspended, or null. */
    fun suspension(serviceId: String): String? = synchronized(lock) { suspended[serviceId] }

    /** The holds are uncertain: refuse conflicts until the Service has answered. */
    fun checkUncertain(serviceId: String) {
        // A suspended Service may have no hold left, and only a successful check lifts the suspension.
        if (registry.markUnconfirmed(serviceId) || registry.needsCheck(serviceId) || suspension(serviceId) != null) start(serviceId)
    }

    /** Verifies holds that are probably fine. They only become uncertain if the Service does not answer. */
    fun checkRoutine(serviceId: String) {
        if (registry.holdsOf(serviceId).isNotEmpty()) start(serviceId)
    }

    /** The Service was bound again or reported a hold, so a check that gave up may succeed now. */
    fun onUpdate(serviceId: String) {
        val wasSuspended = synchronized(lock) { suspended.remove(serviceId) != null }
        if (wasSuspended || registry.needsCheck(serviceId)) start(serviceId)
    }

    private fun start(serviceId: String) {
        synchronized(lock) {
            if (serviceId in running) return
            running[serviceId] = Check()
        }
        telemetry.event("hold_check_started", "service" to serviceId)
        attempt(serviceId)
    }

    private fun attempt(serviceId: String) {
        val binding = bindingOf(serviceId)
        if (binding == null) {
            // Uninstalled, disabled or isolated. Nobody can be asked, but the process may still run.
            if (registry.holdsOf(serviceId).isEmpty()) release(serviceId)
            else retry(serviceId, "the Service is not available")
            return
        }
        binding.whenBound { outcome ->
            when (outcome) {
                is BindOutcome.Failed -> retry(serviceId, outcome.message)
                is BindOutcome.Ready -> {
                    val since = registry.beginCheck()
                    awaitEarlierRequests(outcome.bound) { received ->
                        if (received) takeSnapshot(serviceId, binding, outcome.bound, since)
                        else retry(serviceId, "the Service does not handle requests")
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

    private fun takeSnapshot(serviceId: String, binding: ServiceBinding, bound: BoundService, since: Long) {
        binding.lane.submit({ bound.service.resourceHolds }) { answer ->
            when {
                answer is SyncLane.Outcome.Failed -> retry(serviceId, answer.reason)
                !binding.isCurrent(bound.generation) -> retry(serviceId, "the binding was replaced")
                answer is SyncLane.Outcome.Done && answer.value?.ready != true -> retry(serviceId, "the Service has not finished recovery")
                answer is SyncLane.Outcome.Done -> {
                    registry.applySnapshot(serviceId, bound.entry.identity.packageName, bound.generation, answer.value, since)
                    finish(serviceId, null)
                }
            }
        }
    }

    private fun retry(serviceId: String, reason: String) {
        // From the first failed attempt on, the holds are no longer known to be accurate.
        registry.markUnconfirmed(serviceId)
        val uninstalled = registry.holdsOf(serviceId).let { holds -> holds.isNotEmpty() && holds.none { isInstalled(it.packageName) } }
        val ended = when (processes.stateOf(serviceId)) {
            ServiceProcesses.State.RUNNING -> false
            ServiceProcesses.State.ENDED -> true
            // The system ends the processes of a package that it removes.
            ServiceProcesses.State.UNKNOWN -> uninstalled
        }
        val now = System.nanoTime()
        val released: Boolean
        val giveUp: Boolean
        synchronized(lock) {
            val check = running[serviceId] ?: return
            check.attempts++
            if (ended && check.endedNanos == null) check.endedNanos = now
            released = ended && (uninstalled || now - check.endedNanos!! >= config.holdReleaseMillis * 1_000_000)
            giveUp = !ended && check.attempts >= config.holdCheckAttempts
        }
        when {
            released -> release(serviceId)
            giveUp -> finish(serviceId, reason)
            else -> threads.after(config.holdCheckRetryMillis) { attempt(serviceId) }
        }
    }

    private fun release(serviceId: String) {
        registry.releaseLost(serviceId)
        finish(serviceId, null)
    }

    private fun finish(serviceId: String, failure: String?) {
        val check = synchronized(lock) {
            if (failure == null) suspended.remove(serviceId) else suspended[serviceId] = failure
            running.remove(serviceId)
        } ?: return
        telemetry.time("hold_check", System.nanoTime() - check.startedNanos)
        telemetry.event("hold_check_finished", "service" to serviceId, "attempts" to check.attempts + 1, "suspended" to failure)
    }

    fun describe(): List<String> = synchronized(lock) {
        running.keys.map { "checking $it" } + suspended.map { "suspended ${it.key}: ${it.value}" }
    }

    companion object {
        /** Request IDs of cancellations that only mark a position in the queue of the Service. */
        const val MARKER_PREFIX = "runtime:marker-"
    }
}
