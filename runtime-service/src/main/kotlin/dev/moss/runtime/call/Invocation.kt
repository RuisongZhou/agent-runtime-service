package dev.moss.runtime.call

import dev.moss.runtime.binding.BoundService
import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.connection.ClientConnection
import dev.moss.runtime.contract.CapabilityDeclaration
import dev.moss.runtime.contract.RequestBody
import dev.moss.runtime.contract.RuntimeRequest
import java.util.concurrent.ScheduledFuture

/**
 * One call in flight. Guarded by its own monitor, which is also held while the request is handed to
 * the Service so that a cancellation can never overtake it.
 */
class Invocation(
    val id: String,
    val connection: ClientConnection,
    val request: RuntimeRequest,
    val call: RequestBody.Call,
    /** Monotonic, so a step of the wall clock does not affect calls under way. */
    private val expiresNanos: Long,
) {
    enum class Phase {
        /** Nothing has been sent. The platform can end the call with certainty. */
        PENDING,

        /** The Service may have acted. Only its answer is authoritative. */
        DISPATCHED,

        /** The caller has its answer. A late terminal callback may still update the hold. */
        SETTLED,
    }

    val isExpired: Boolean get() = System.nanoTime() - expiresNanos >= 0

    @Volatile var phase = Phase.PENDING

    /** The caller lost the Service in the meantime. It may have it again, but this call starts nothing new there. */
    @Volatile var withheld = false
    var entry: CatalogEntry? = null
    var capability: CapabilityDeclaration? = null
    var bound: BoundService? = null
    var holdId: String? = null

    /** Set by the first terminal callback. Later ones are ignored. */
    var terminalSeen = false
    var timer: ScheduledFuture<*>? = null
    val startedNanos = System.nanoTime()
    var dispatchedNanos = 0L
    var progressWindowNanos = 0L
    var progressInWindow = 0
}
