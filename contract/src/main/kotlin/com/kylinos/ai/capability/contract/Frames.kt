package com.kylinos.ai.capability.contract

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Framing for stream transports: a big-endian uint32 length followed by a UTF-8 JSON object
 * {"type": ..., "body": {...}}. See contract/wire/README.md.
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

    fun encode(type: String, body: JsonElement): ByteArray {
        val json = buildJsonObject {
            put("type", type)
            put("body", body)
        }.toUtf8()
        val frame = ByteArray(4 + json.size)
        for (i in 0 until 4) frame[i] = (json.size ushr (24 - 8 * i)).toByte()
        json.copyInto(frame, 4)
        return frame
    }

    fun write(output: OutputStream, type: String, body: JsonElement) {
        output.write(encode(type, body))
        output.flush()
    }
}

@InternalCapabilityApi
data class Frame(val type: String, val body: JsonObject)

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
        val bytes = ByteArray(length)
        try {
            input.readFully(bytes)
        } catch (e: EOFException) {
            throw FrameException("stream ended inside a frame")
        }
        // A stream can carry many callers. One bad message must not end it for the others.
        val json = try {
            BoundedJson.parseObject(bytes, Frames.MAX_FRAME_BYTES, ContractLimits.MAX_ENVELOPE_DEPTH + 1)
        } catch (e: MalformedJsonException) {
            return MALFORMED
        }
        return Frame(json.string("type") ?: return MALFORMED, json["body"] as? JsonObject ?: return MALFORMED)
    }

    private companion object {
        val MALFORMED = Frame(Frames.MALFORMED, JsonObject(emptyMap()))
    }
}
