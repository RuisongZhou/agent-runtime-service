package dev.moss.runtime.resource

import dev.moss.runtime.RuntimeConfig
import dev.moss.runtime.RuntimeThreads
import dev.moss.runtime.binding.BindOutcome
import dev.moss.runtime.binding.ServiceBinding
import dev.moss.runtime.binding.SyncLane
import dev.moss.runtime.observe.Telemetry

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

    /** Reason why the exclusive capabilities of the Service are suspended, or null. */
    fun suspension(serviceId: String): String? = synchronized(lock) { suspended[serviceId] }

    /** The holds are uncertain: refuse conflicts until the Service has answered. */
    fun checkUncertain(serviceId: String) {
        if (registry.markUnconfirmed(serviceId) || registry.needsCheck(serviceId)) start(serviceId)
    }

    /** Verifies holds that are probably fine. They only become uncertain if the Service does not answer. */
    fun checkRoutine(serviceId: String) {
        if (registry.holdsOf(serviceId).isNotEmpty()) start(serviceId)
    }

    /** The Service was bound again, so a check that gave up may succeed now. */
    fun onBound(serviceId: String) {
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
                    binding.lane.submit({ outcome.bound.service.resourceHolds }) { answer ->
                        when {
                            answer is SyncLane.Outcome.Failed -> retry(serviceId, answer.reason)
                            !binding.isCurrent(outcome.bound.generation) -> retry(serviceId, "the binding was replaced")
                            answer is SyncLane.Outcome.Done && answer.value?.ready != true -> retry(serviceId, "the Service has not finished recovery")
                            answer is SyncLane.Outcome.Done -> {
                                val identity = outcome.bound.entry.identity
                                registry.applySnapshot(serviceId, identity.packageName, outcome.bound.generation, answer.value, since)
                                finish(serviceId, null)
                            }
                        }
                    }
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
}
