package com.kylinos.ai.capability.contract

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Framing for stream transports: a big-endian uint32 length followed by a UTF-8 JSON object
 * {"type": ..., "body": {...}}. With the highest bit of the length set, another uint32 length and that many bytes
 * of file content follow the JSON. See contract/wire/README.md.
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

    /** Type of a frame whose content is not a valid message. Its length was fine, so the stream goes on. */
    const val MALFORMED = "malformed"

    internal const val CONTENT_FOLLOWS = 1 shl 31

    fun encode(type: String, body: JsonElement, content: ByteArray? = null): ByteArray {
        val json = buildJsonObject {
            put("type", type)
            put("body", body)
        }.toUtf8()
        val frame = ByteBuffer.allocate(4 + json.size + if (content == null) 0 else 4 + content.size)
        frame.putInt(if (content == null) json.size else json.size or CONTENT_FOLLOWS).put(json)
        if (content != null) frame.putInt(content.size).put(content)
        return frame.array()
    }

    fun write(output: OutputStream, type: String, body: JsonElement, content: ByteArray? = null) {
        output.write(encode(type, body, content))
        output.flush()
    }
}

/** [content] is a part of a file. Null when the frame carries none, which differs from an empty one. */
@InternalCapabilityApi
data class Frame(val type: String, val body: JsonObject, val content: ByteArray? = null)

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
        val header = (first shl 24) or (input.readUnsignedByte() shl 16) or
            (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
        val length = header and Frames.CONTENT_FOLLOWS.inv()
        if (length !in 1..Frames.MAX_FRAME_BYTES) throw FrameException("invalid frame length")
        val bytes = read(length)
        val content = if (header == length) null else {
            val size = input.readInt()
            if (size !in 0..ContractLimits.MAX_FILE_CHUNK_BYTES) throw FrameException("invalid content length")
            read(size)
        }
        // A stream can carry many callers. One bad message must not end it for the others.
        val json = try {
            BoundedJson.parseObject(bytes, Frames.MAX_FRAME_BYTES, ContractLimits.MAX_ENVELOPE_DEPTH + 1)
        } catch (e: MalformedJsonException) {
            return MALFORMED
        }
        return Frame(json.string("type") ?: return MALFORMED, json["body"] as? JsonObject ?: return MALFORMED, content)
    }

    private fun read(length: Int) = try {
        ByteArray(length).also(input::readFully)
    } catch (e: EOFException) {
        throw FrameException("stream ended inside a frame")
    }

    private companion object {
        val MALFORMED = Frame(Frames.MALFORMED, JsonObject(emptyMap()))
    }
}
