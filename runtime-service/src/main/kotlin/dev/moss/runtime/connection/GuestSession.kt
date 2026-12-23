package dev.moss.runtime.connection

import dev.moss.runtime.RuntimeConfig
import dev.moss.runtime.RuntimeCore
import dev.moss.runtime.contract.ErrorCodes
import dev.moss.runtime.contract.Frame
import dev.moss.runtime.contract.FrameException
import dev.moss.runtime.contract.FrameReader
import dev.moss.runtime.contract.Frames
import dev.moss.runtime.contract.Hello
import dev.moss.runtime.contract.MalformedJsonException
import dev.moss.runtime.contract.Operation
import dev.moss.runtime.contract.string
import dev.moss.runtime.contract.wireValueOrNull
import dev.moss.runtime.policy.Caller
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import kotlinx.serialization.json.JsonElement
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

    @Volatile
    private var lastHeardNanos = System.nanoTime()

    @Volatile
    private var established = false

    @Volatile
    private var closed = false

    /** Blocks until the stream ends. The caller provides the thread. */
    fun run() {
        var connection: ClientConnection? = null
        var reason = "the peer disconnected"
        try {
            val writerThread = Thread(writer::run, "guest-writer-$guestId").apply { isDaemon = true }
            writerThread.start()
            core.after(config.handshakeMillis) { if (!established) stream.close() }
            connection = handshake() ?: return
            established = true
            keepAlive()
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
        return when (val result = core.connect(hello, caller, channel)) {
            is RuntimeCore.ConnectResult.Connected -> {
                writer.control(Frames.WELCOME, result.welcome.toJson())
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
            operation != null -> core.submit(connection, operation, frame.body)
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

    /** Detects a peer that vanished without closing the stream. */
    private fun keepAlive() {
        core.after(config.pingMillis) {
            if (closed) return@after
            val silentMillis = (System.nanoTime() - lastHeardNanos) / 1_000_000
            if (silentMillis > config.silenceMillis) stream.close()
            else {
                // Lets the guest follow a host clock that was adjusted.
                writer.control(Frames.PING, buildJsonObject { put("time", Instant.now().toString()) })
                keepAlive()
            }
        }
    }

    private val channel = object : ClientChannel {
        override fun response(message: JsonObject) = writer.control(Frames.RESPONSE, message)
        override fun progress(message: JsonObject) = writer.droppable(Frames.PROGRESS, message)
        override fun event(message: JsonObject) = writer.event(Frames.EVENT, message)
        override fun subscriptionClosed(message: JsonObject) {
            if (message.string("reason") == ErrorCodes.PERMISSION_DENIED) writer.withdraw(message)
            writer.event(Frames.SUBSCRIPTION_CLOSED, message)
        }
        override fun catalogChanged(revision: String) =
            writer.control(Frames.CATALOG_CHANGED, buildJsonObject { put("catalogRevision", revision) })
        override fun close(reason: String) = writer.finish(reason)
    }

    /** Writes responses and notices ahead of events. A peer that stops reading loses the connection. */
    private inner class FrameWriter(private val output: OutputStream) {
        private val lock = Object()
        private val control = ArrayDeque<Queued>()
        private val events = ArrayDeque<Queued>()
        private var queuedBytes = 0
        private var finished = false

        fun control(type: String, body: JsonElement) = enqueue(control, Queued(Frames.encode(type, body)))

        /** Bounded by the event window of each subscription. */
        fun event(type: String, body: JsonObject) = enqueue(events, Queued(Frames.encode(type, body), subscriptionOf(body)))

        /** Events of a subscription the caller may no longer have do not leave the host any more. */
        fun withdraw(subscription: JsonObject) = synchronized(lock) {
            val key = subscriptionOf(subscription)
            events.filter { it.subscription == key }.forEach { queuedBytes -= it.bytes.size }
            events.removeAll { it.subscription == key }
            Unit
        }

        private fun subscriptionOf(body: JsonObject) = body.string("serviceId") to body.string("subscriptionId")

        fun droppable(type: String, body: JsonElement) {
            synchronized(lock) { if (control.size > MAX_CONTROL_FRAMES / 4) return }
            control(type, body)
        }

        private fun enqueue(queue: ArrayDeque<Queued>, frame: Queued) {
            val overflow = synchronized(lock) {
                if (finished) return
                queue.addLast(frame)
                queuedBytes += frame.bytes.size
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
                        while (control.isEmpty() && events.isEmpty() && !finished) lock.wait()
                        (control.removeFirstOrNull() ?: events.removeFirstOrNull())?.also { queuedBytes -= it.bytes.size }
                    } ?: break
                    output.write(frame.bytes)
                    output.flush()
                }
            } catch (e: IOException) {
                // The reader sees the same broken stream and reports it.
            } finally {
                stream.close()
            }
        }
    }

    private class Queued(val bytes: ByteArray, val subscription: Pair<String?, String?>? = null)

    private companion object {
        val EMPTY = JsonObject(emptyMap())
        const val MAX_CONTROL_FRAMES = 512
        const val MAX_QUEUED_BYTES = 8 * 1024 * 1024
    }
}
