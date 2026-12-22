package dev.moss.runtime.resource

import dev.moss.runtime.RuntimeConfig
import dev.moss.runtime.RuntimeThreads
import android.os.RemoteException
import dev.moss.runtime.binding.BindOutcome
import dev.moss.runtime.binding.BoundService
import dev.moss.runtime.binding.ServiceBinding
import dev.moss.runtime.binding.SyncLane
import dev.moss.runtime.observe.Telemetry
import dev.moss.runtime.spi.CancelRequest
import dev.moss.runtime.spi.CancelResult
import dev.moss.runtime.spi.ICancelCallback
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Confirms on the host, without the Service, that an old operation is gone and cannot resume. */
fun interface HostHoldVerifier {
    fun isReleased(holds: List<Hold>): Boolean
}

/**
 * Checks holds with the Service that owns them, and only with that Service.
 *
 * A check that keeps failing suspends the exclusive capabilities of the Service. Its holds stay in
 * place, so conflicting requests are still refused, and the next binding or release starts over.
 */
class HoldReconciler(
    private val registry: HoldRegistry,
    private val threads: RuntimeThreads,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    private val verifier: HostHoldVerifier,
    private val bindingOf: (serviceId: String) -> ServiceBinding?,
) {
    private class Check(var attempts: Int = 0, val startedNanos: Long = System.nanoTime())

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
            // Uninstalled or disabled: the route is gone, but an external activity may still be running.
            if (registry.holdsOf(serviceId).isEmpty() || verifier.isReleased(registry.holdsOf(serviceId))) {
                registry.clearVerified(serviceId)
                finish(serviceId, null)
            } else {
                finish(serviceId, "the Service is not available and its holds cannot be verified")
            }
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
        val giveUp = synchronized(lock) {
            val check = running[serviceId] ?: return
            ++check.attempts >= config.holdCheckAttempts
        }
        // From the first failed attempt on, the holds are no longer known to be accurate.
        registry.markUnconfirmed(serviceId)
        if (giveUp) finish(serviceId, reason)
        else threads.after(config.holdCheckRetryMillis) { attempt(serviceId) }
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
