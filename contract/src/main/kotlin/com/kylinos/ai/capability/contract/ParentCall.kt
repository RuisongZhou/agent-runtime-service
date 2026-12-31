package com.kylinos.ai.capability.contract

import java.time.Instant

/**
 * A call that a Service is working on, as seen by the calls it makes to other Services for it. The Service SDK
 * implements it, and the client SDK takes the time limit, the cancellation and the context from it. Apps only pass
 * it on, and later versions may add members.
 */
interface ParentCall {
    val sessionId: String?
    val projectId: String?

    /** Nobody waits for the answer after this moment. */
    val deadline: Instant
    val isCancelled: Boolean

    /** Runs [action] when cancellation arrives, or right away when it already did. Must return quickly. */
    fun onCancel(action: () -> Unit)
}
