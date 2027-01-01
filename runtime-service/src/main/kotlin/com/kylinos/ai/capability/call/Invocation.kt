package com.kylinos.ai.capability.call

import com.kylinos.ai.capability.binding.BoundService
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.RequestBody
import com.kylinos.ai.capability.contract.RuntimeRequest
import com.kylinos.ai.capability.file.NamedFile
import com.kylinos.ai.capability.policy.Permit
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
    /** What the caller could use when the request arrived, and has not lost since. */
    val permit: Permit,
    /** Monotonic, so a step of the wall clock does not affect calls under way. */
    private val expiresNanos: Long,
    /** Handed over by the caller. Closed with the answer, so that uploads count for as long as the Service may read them. */
    val files: List<NamedFile>,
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
