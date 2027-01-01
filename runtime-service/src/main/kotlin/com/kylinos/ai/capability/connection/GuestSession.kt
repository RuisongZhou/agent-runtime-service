package com.kylinos.ai.capability.connection

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Frame
import com.kylinos.ai.capability.contract.FrameException
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.ProtoFrames
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.policy.Caller
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Serves one guest over a connected byte stream. How the stream was established, and by which side,
 * does not matter here: vsock, a socket pair and a local socket all look the same.
 */
class GuestSession(
    private val core: RuntimeCore,
    private val config: RuntimeConfig,
    /** Vouched for by the host component that provided the stream. */
    private val guestId: String,
    private val frames: FrameReader,
    output: OutputStream,
    private val stream: Closeable,
    private val caller: Caller = Caller("guest:$guestId", Caller.Kind.GUEST, diagnostics = false),
) {
    private val writer = FrameWriter(output)

    /** The peer reads the compact form of frames. */
    @Volatile
    private var compact = false

    @Volatile
    private var lastHeardNanos = System.nanoTime()

    @Volatile
    private var established = false

    @Volatile
    private var closed = false

    @Volatile
    private var offline = false

    /** Blocks until the stream ends. The caller provides the thread. */
    fun run() {
        var connection: ClientConnection? = null
        var reason = "the peer disconnected"
        try {
            val writerThread = Thread(writer::run, "guest-writer-$guestId").apply { isDaemon = true }
            writerThread.start()
            val timeout = core.after(config.handshakeMillis) { if (!established) stream.close() }
            connection = handshake() ?: return
            established = true
            timeout.cancel(false)
            ping()
            watch(config.silenceMillis)
            while (true) {
                val frame = frames.next() ?: break
                lastHeardNanos = System.nanoTime()
                handle(connection, frame)
            }
        } catch (e: FrameException) {
            reason = "protocol error: ${e.message}"
        } catch (e: IOException) {
            reason = "the stream failed"
        } finally {
            closed = true
            if (offline) reason = "nothing was heard for ${config.silenceMillis} ms, the peer is asleep or gone"
            connection?.let { core.disconnect(it, reason) }
            writer.finish(reason)
        }
    }

    private fun handshake(): ClientConnection? {
        val frame = frames.next() ?: return null
        if (frame.type != Frames.HELLO) throw FrameException("expected hello")
        val hello = try {
            Hello.fromJson(frame.body)
        } catch (e: MalformedJsonException) {
            throw FrameException(e.message!!)
        }
        compact = (frame.body["encodings"] as? JsonArray).orEmpty().contains(JsonPrimitive(ProtoFrames.ENCODING))
        return when (val result = core.connect(hello, caller, channel)) {
            is RuntimeCore.ConnectResult.Connected -> {
                val encoding = if (compact) mapOf("encoding" to JsonPrimitive(ProtoFrames.ENCODING)) else emptyMap()
                writer.control(Frames.WELCOME, JsonObject(result.welcome.toJson() + encoding))
                result.connection
            }
            is RuntimeCore.ConnectResult.Refused -> {
                writer.finish(result.message, result.code)
                null
            }
        }
    }

    private fun handle(connection: ClientConnection, frame: Frame) {
        val operation = wireValueOrNull<Operation>(frame.type)
        when {
            operation != null -> core.submit(connection, operation, frame.body, frame.part)
            frame.type == Frames.ACK_EVENTS -> {
                val service = frame.body.string("serviceId")
                val subscription = frame.body.string("subscriptionId")
                val count = (frame.body["count"] as? JsonPrimitive)?.intOrNull
                if (service != null && subscription != null && count != null) core.acknowledgeEvents(connection, service, subscription, count)
            }
            frame.type == Frames.DROP_SUBSCRIPTION -> {
                val service = frame.body.string("serviceId")
                val subscription = frame.body.string("subscriptionId")
                if (service != null && subscription != null) core.dropSubscription(connection, service, subscription)
            }
            frame.type == Frames.PING -> writer.control(Frames.PONG, EMPTY)
            frame.type == Frames.PONG -> Unit
            frame.type == Frames.GOODBYE -> throw FrameException("the guest said goodbye")
            // Later minor revisions may add optional messages.
            else -> Unit
        }
    }

    /** Makes a living peer answer, and lets it follow a host clock that was adjusted. */
    private fun ping() {
        core.after(config.pingMillis) {
            if (closed) return@after
            writer.control(Frames.PING, buildJsonObject { put("time", Instant.now().toString()) })
            ping()
        }
    }

    /** Detects a peer that vanished without closing the stream, like a machine that was suspended. */
    private fun watch(delayMillis: Long) {
        core.after(delayMillis) {
            if (closed) return@after
            val leftMillis = config.silenceMillis - (System.nanoTime() - lastHeardNanos) / 1_000_000
            if (leftMillis > 0) return@after watch(leftMillis)
            offline = true
            stream.close()
        }
    }

    private val channel = object : ClientChannel {
        override fun response(message: JsonObject, content: FramePart?) = when {
            content == null -> writer.control(Frames.RESPONSE, message)
            compact -> writer.file(Frames.RESPONSE, message, content)
            else -> writer.control(Frames.RESPONSE, EnvelopeCodec.encodeResponse(RuntimeResponse.notStarted(
                message.string("requestId")!!, ErrorCodes.INVALID_REQUEST, "parts of files need the protobuf encoding",
            )))
        }
        override fun progress(message: JsonObject) = writer.droppable(Frames.PROGRESS, message)
        override fun event(message: JsonObject) = writer.event(Frames.EVENT, message, message.string("serviceId"))
        override fun subscriptionClosed(message: JsonObject) = writer.event(Frames.SUBSCRIPTION_CLOSED, message)
        override fun withhold(services: Set<String>) = writer.withhold(services)
        override fun catalogChanged(revision: String) =
            writer.control(Frames.CATALOG_CHANGED, buildJsonObject { put("catalogRevision", revision) })
        override fun close(reason: String) = writer.finish(reason)
    }

    /** Writes responses and notices ahead of events, and content of files last. A peer that stops reading loses the connection. */
    private inner class FrameWriter(private val output: OutputStream) {
        private val lock = Object()
        private val control = ArrayDeque<Queued>()
        private val events = ArrayDeque<Queued>()
        private val files = ArrayDeque<Queued>()
        private var queuedBytes = 0
        private var finished = false

        fun control(type: String, body: JsonObject) = enqueue(control, Queued(Frames.encode(type, body, compact)))

        /** Bounded by the event window of each subscription. */
        fun event(type: String, body: JsonObject, content: String? = null) = enqueue(events, Queued(Frames.encode(type, body, compact), content))

        /** Bounded by the file operations of the connection. */
        fun file(type: String, body: JsonObject, part: FramePart) =
            enqueue(files, Queued(Frames.encodeHead(type, body, compact = true, part.size), part = part))

        /** Also covers subscriptions that ended before, which nobody else remembers. */
        fun withhold(services: Set<String>) = synchronized(lock) {
            events.filter { it.content in services }.forEach { queuedBytes -= it.size }
            events.removeAll { it.content in services }
            Unit
        }

        fun droppable(type: String, body: JsonObject) {
            synchronized(lock) { if (control.size > MAX_CONTROL_FRAMES / 4) return }
            control(type, body)
        }

        private fun enqueue(queue: ArrayDeque<Queued>, frame: Queued) {
            val overflow = synchronized(lock) {
                if (finished) return
                queue.addLast(frame)
                queuedBytes += frame.size
                lock.notifyAll()
                control.size > MAX_CONTROL_FRAMES || queuedBytes > MAX_QUEUED_BYTES
            }
            if (overflow) stream.close()
        }

        fun finish(reason: String, code: String? = null) {
            synchronized(lock) {
                if (finished) return
                control.addLast(Queued(Frames.encode(Frames.GOODBYE, buildJsonObject {
                    code?.let { put("code", it) }
                    put("reason", reason)
                })))
                finished = true
                lock.notifyAll()
            }
            // An agent that stopped reading would otherwise keep its stream after the access ended.
            if (caller.kind == Caller.Kind.AGENT) core.after(config.farewellMillis, stream::close)
        }

        fun run() {
            try {
                while (true) {
                    val frame = synchronized(lock) {
                        while (control.isEmpty() && events.isEmpty() && files.isEmpty() && !finished) lock.wait()
                        (control.removeFirstOrNull() ?: events.removeFirstOrNull() ?: files.removeFirstOrNull())?.also { queuedBytes -= it.size }
                    } ?: break
                    output.write(frame.bytes)
                    frame.part?.let {
                        output.write(it.buffer, it.offset, it.size)
                        it.release()
                    }
                    output.flush()
                }
            } catch (e: IOException) {
                // The reader sees the same broken stream and reports it.
            } finally {
                stream.close()
            }
        }
    }

    /** [content] is the Service whose content it carries. Notices of the platform have none. [part] follows the [bytes]. */
    private class Queued(val bytes: ByteArray, val content: String? = null, val part: FramePart? = null) {
        val size = bytes.size + (part?.size ?: 0)
    }

    private companion object {
        val EMPTY = JsonObject(emptyMap())
        const val MAX_CONTROL_FRAMES = 512
        const val MAX_QUEUED_BYTES = 8 * 1024 * 1024
    }
}
