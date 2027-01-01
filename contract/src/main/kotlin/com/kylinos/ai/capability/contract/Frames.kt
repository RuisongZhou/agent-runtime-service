package com.kylinos.ai.capability.contract

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Framing for stream transports: a big-endian uint32 length followed by a UTF-8 JSON object
 * {"type": ..., "body": {...}} or its compact form, see [ProtoFrames]. See contract/wire/README.md.
 */
@InternalCapabilityApi
object Frames {
    const val MAX_FRAME_BYTES = ContractLimits.MAX_MESSAGE_BYTES + 4 * 1024

    const val HELLO = "hello"
    const val WELCOME = "welcome"
    const val RESPONSE = "response"
    const val PROGRESS = "progress"
    const val EVENT = "event"
    const val ACK_EVENTS = "ackEvents"
    const val DROP_SUBSCRIPTION = "dropSubscription"
    const val SUBSCRIPTION_CLOSED = "subscriptionClosed"
    const val CATALOG_CHANGED = "catalogChanged"
    const val GOODBYE = "goodbye"
    const val PING = "ping"
    const val PONG = "pong"

    /** First frame from a trusted host gateway. Names the guest that owns the stream. */
    const val GUEST = "guest"

    /** First frame from an agent in another app, answered before `hello`. */
    const val PAIR = "pair"
    const val PAIR_RESULT = "pairResult"

    /** First frame from a peer whose secret the Runtime has seen before. It names the secret without telling it. */
    const val IDENTIFY = "identify"

    /** Sent by both sides after [IDENTIFY]. Shows that the sender knows the secret as well. */
    const val PROOF = "proof"

    /** Type of a frame whose content is not a valid message. Its length was fine, so the stream goes on. */
    const val MALFORMED = "malformed"

    /** [compact] when the peer has agreed to it. Not every frame has a compact form, and no other form has room for a [part]. */
    fun encode(type: String, body: JsonObject, compact: Boolean = false, part: ByteArray? = null): ByteArray =
        encodeHead(type, body, compact, part?.size).let { if (part == null) it else it + part }

    /** The same without the part, of which [partSize] bytes have to follow. */
    fun encodeHead(type: String, body: JsonObject, compact: Boolean, partSize: Int?): ByteArray {
        val head = (if (compact) ProtoFrames.encode(type, body, partSize) else null) ?: buildJsonObject {
            require(partSize == null) { "only the compact form carries files" }
            put("type", type)
            put("body", body)
        }.toUtf8()
        val size = head.size + (partSize ?: 0)
        val frame = ByteArray(4 + head.size)
        for (i in 0 until 4) frame[i] = (size ushr (24 - 8 * i)).toByte()
        head.copyInto(frame, 4)
        return frame
    }

    /** A buffer for a [FramePart] of any size. It can still have content of an earlier one. */
    fun partBuffer(): ByteArray = LargeBuffers.take()

    fun write(output: OutputStream, type: String, body: JsonObject, part: ByteArray? = null) {
        output.write(encode(type, body, compact = part != null, part))
        output.flush()
    }
}

/** [part] is a part of a file. Null when the frame carries none, which differs from an empty one. */
@InternalCapabilityApi
data class Frame(val type: String, val body: JsonObject, val part: FramePart? = null)

/** A part of a file, which is only a section of the [buffer]. */
@InternalCapabilityApi
class FramePart(val buffer: ByteArray, val offset: Int = 0, val size: Int = buffer.size) {
    /** Only for the last one who uses it. The next part gets the buffer. Without this it goes to the garbage collector. */
    fun release() = LargeBuffers.give(buffer)

    fun toByteArray(): ByteArray = buffer.copyOfRange(offset, offset + size)
}

/** Parts come in quick succession, and new memory for each of them would keep the garbage collector busy. */
private object LargeBuffers {
    /** Frames of this size and above. */
    const val MIN_BYTES = 128 * 1024
    private const val MAX_SPARE = 8
    private val spare = ArrayDeque<ByteArray>()

    fun take(): ByteArray = synchronized(spare) { spare.removeLastOrNull() } ?: ByteArray(Frames.MAX_FRAME_BYTES)

    fun give(buffer: ByteArray) = synchronized(spare) {
        // Two frames in one buffer would mix files of different callers.
        if (buffer.size == Frames.MAX_FRAME_BYTES && spare.size < MAX_SPARE && spare.none { it === buffer }) spare.addLast(buffer)
    }
}

/** Broken framing cannot be resynchronised, so the stream must be closed. */
@InternalCapabilityApi
class FrameException(message: String) : IOException(message)

@InternalCapabilityApi
class FrameReader(input: InputStream) {
    private val input = DataInputStream(input)

    /** Returns null on a clean end of stream between two frames. */
    fun next(): Frame? {
        val first = input.read()
        if (first < 0) return null
        val length = (first shl 24) or (input.readUnsignedByte() shl 16) or
            (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
        if (length <= 0 || length > Frames.MAX_FRAME_BYTES) throw FrameException("invalid frame length")
        val large = length >= LargeBuffers.MIN_BYTES
        val bytes = if (large) LargeBuffers.take() else ByteArray(length)
        try {
            input.readFully(bytes, 0, length)
        } catch (e: EOFException) {
            throw FrameException("stream ended inside a frame")
        }
        // A stream can carry many callers. One bad message must not end it for the others.
        return try {
            if (ProtoFrames.isProto(bytes)) ProtoFrames.decode(bytes, length)
            else fromJson(if (large) bytes.copyOf(length) else bytes) ?: MALFORMED
        } catch (e: MalformedJsonException) {
            MALFORMED
        }
    }

    private fun fromJson(bytes: ByteArray): Frame? {
        val json = BoundedJson.parseObject(bytes, Frames.MAX_FRAME_BYTES, ContractLimits.MAX_ENVELOPE_DEPTH + 1)
        return Frame(json.string("type") ?: return null, json["body"] as? JsonObject ?: return null)
    }

    private companion object {
        val MALFORMED = Frame(Frames.MALFORMED, JsonObject(emptyMap()))
    }
}
