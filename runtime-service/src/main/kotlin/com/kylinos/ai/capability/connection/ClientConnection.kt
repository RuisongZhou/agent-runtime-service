package com.kylinos.ai.capability.connection

import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.file.NamedFile
import com.kylinos.ai.capability.policy.Caller
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject

/** Delivers messages to one client. Implementations must not block the caller. */
interface ClientChannel {
    /** [content] is a part of a file, which only streams can carry. */
    fun response(message: JsonObject, content: FramePart? = null)

    /** Progress may be dropped when the client is slow. */
    fun progress(message: JsonObject)
    fun event(message: JsonObject)
    fun subscriptionClosed(message: JsonObject)
    fun catalogChanged(revision: String)

    /** Events of these Services that are still waiting must not be delivered any more. */
    fun withhold(services: Set<String>) = Unit
    fun close(reason: String)
}

/** One caller connection. Calls and subscriptions belong to it and never move to a later one. */
class ClientConnection(
    val generation: Long,
    val caller: Caller,
    val channel: ClientChannel,
    instanceId: String,
    /** Handles requests in the order they arrived, so a cancellation always finds its call. */
    val lane: Executor,
) {
    val connectedNanos = System.nanoTime()

    /** Holder identity for local callers without an Agent session. Not reusable after a reconnect. */
    val internalSessionId = "${ContractNames.INTERNAL_SESSION_PREFIX}${instanceId.take(8)}:$generation"

    /** Requests that arrived and were not handled yet. */
    val unread = AtomicInteger()

    /** The usable requests that [lane] has read, in order. They stay here while the catalog is refreshed. Only touched on [lane]. */
    val waiting = ArrayDeque<Waiting>()

    /** [files] came with the request. Whoever gives up on it closes them. */
    class Waiting(val files: List<NamedFile>, val handle: () -> Unit)

    /** True while something in [waiting] needs a wake-up. For other threads, but only written on [lane]. */
    @Volatile
    var hasWaiting = false

    /** What will look at [waiting] again. There is never more than one, however many requests wait. */
    val wakeUp = AtomicReference(WakeUp.NONE)

    enum class WakeUp {
        NONE,

        /** The end of a refresh or a timer brings it. */
        SCHEDULED,

        /** It is on [lane]. */
        QUEUED,
    }

    /** Control operations in progress, counted apart from calls. */
    val controlOperations = AtomicInteger()

    /** Reads and uploads of files in progress. */
    val fileOperations = AtomicInteger()

    /** False until a rescan requested by this connection was published. Requests wait for it. */
    @Volatile
    var catalogCurrent = true

    @Volatile
    var open = true
        private set

    fun respond(response: RuntimeResponse, content: FramePart? = null) {
        if (open) channel.response(EnvelopeCodec.encodeResponse(response), content)
    }

    /** Returns false when it was closed before. */
    fun markClosed(): Boolean = synchronized(this) { open.also { open = false } }
}
