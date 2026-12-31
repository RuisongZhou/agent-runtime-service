package com.kylinos.ai.capability.contract

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Compact form of the frames that carry requests, answers and events: contract/wire/frames.proto.
 *
 * Written by hand, because the few rules it needs do not justify a library in every app that uses an SDK. The tests
 * compare the fields below with the file and the bytes with those of the official compiler.
 */
@InternalCapabilityApi
object ProtoFrames {
    /** Name of this form in the handshake. */
    const val ENCODING = "protobuf"

    /** Null when the frame has something that this form has no field for. It is sent as JSON then. */
    fun encode(type: String, body: JsonObject): ByteArray? {
        val output = ByteArrayOutputStream()
        val field = FRAME.fields.find { it.key == type } ?: return null
        return if (write(field, body, output)) output.toByteArray() else null
    }

    /**
     * JSON content is checked and kept as text. Content that is not valid is left out, so that the request can still
     * be answered. Throws [MalformedJsonException] when the frame itself cannot be read.
     */
    fun decode(bytes: ByteArray): Frame {
        val body = Input(bytes, 0, bytes.size).read(FRAME)
        val (type, content) = body.entries.singleOrNull() ?: throw MalformedJsonException("expected one body")
        return Frame(type, content as JsonObject)
    }

    /** Whether a frame is in this form. No field of [FRAME] starts with one of the bytes a JSON object can start with. */
    fun isProto(content: ByteArray): Boolean = when (content[0].toInt().toChar()) {
        '{', ' ', '\n', '\r', '\t' -> false
        else -> true
    }

    private fun write(message: Message, body: JsonObject, output: ByteArrayOutputStream): Boolean {
        val written = message.byKey.count { (key, fields) ->
            val value = body[key]
            value != null && fields.any { write(it, value, output) }
        }
        return written == body.size
    }

    /** Writes nothing when the value does not fit. */
    private fun write(field: Field, value: JsonElement, output: ByteArrayOutputStream): Boolean {
        val literal = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content
        when (field.kind) {
            Kind.NUMBER -> output.write(field, literal?.toLongOrNull() ?: return false)
            Kind.FLAG -> output.write(field, if (literal?.toBooleanStrictOrNull() ?: return false) 1 else 0)
            Kind.TEXT -> output.write(field, (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.toByteArray() ?: return false)
            Kind.JSON -> output.write(field, value.toUtf8())
            Kind.MESSAGE -> {
                val content = ByteArrayOutputStream()
                if (value !is JsonObject || !write(field.message!!, value, content)) return false
                output.write(field, content.toByteArray())
            }
        }
        return true
    }

    private fun ByteArrayOutputStream.write(field: Field, number: Long) {
        writeVarint(field.number.toLong() shl 3 or VARINT.toLong())
        writeVarint(number)
    }

    private fun ByteArrayOutputStream.write(field: Field, content: ByteArray) {
        writeVarint(field.number.toLong() shl 3 or BYTES.toLong())
        writeVarint(content.size.toLong())
        write(content, 0, content.size)
    }

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var rest = value
        while (rest and 0x7F.inv() != 0L) {
            write((rest.toInt() and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        write(rest.toInt())
    }

    private class Input(private val bytes: ByteArray, private var at: Int, private val end: Int) {
        fun read(message: Message): JsonObject {
            val body = LinkedHashMap<String, JsonElement>()
            while (at < end) {
                val tag = varint()
                val type = (tag and 7).toInt()
                val number = tag ushr 3
                val field = message.fields.find { it.number.toLong() == number }
                if (field == null) {
                    skip(number, type)
                    continue
                }
                if (type != if (field.kind == Kind.NUMBER || field.kind == Kind.FLAG) VARINT else BYTES) malformed()
                val value = value(field) ?: continue
                // Peers could otherwise disagree about which one counts.
                if (body.put(field.key, value) != null) malformed()
            }
            return JsonObject(body)
        }

        private fun value(field: Field): JsonElement? = when (field.kind) {
            Kind.NUMBER -> JsonPrimitive(varint())
            Kind.FLAG -> JsonPrimitive(varint() != 0L)
            Kind.TEXT -> JsonPrimitive(text(length()))
            Kind.MESSAGE -> {
                val length = length()
                Input(bytes, at, at + length).read(field.message!!).also { at += length }
            }
            Kind.JSON -> {
                val length = length()
                val content = bytes.copyOfRange(at, at + length)
                at += length
                try {
                    BoundedJson.raw(content, maxDepth = field.maxDepth)
                } catch (e: MalformedJsonException) {
                    null
                }
            }
        }

        private fun text(length: Int): String = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, at, length)).toString().also { at += length }
        } catch (e: CharacterCodingException) {
            malformed()
        }

        /** Passes over a field that a later version added. */
        private fun skip(number: Long, type: Int) {
            if (number == 0L) malformed()
            when (type) {
                VARINT -> varint()
                FIXED64 -> advance(8)
                BYTES -> advance(length())
                FIXED32 -> advance(4)
                else -> malformed()
            }
        }

        private fun advance(count: Int) {
            if (count > end - at) malformed()
            at += count
        }

        /** Of the content that follows, which is all there. */
        private fun length(): Int {
            val length = varint()
            if (length < 0 || length > end - at) malformed()
            return length.toInt()
        }

        private fun varint(): Long {
            var value = 0L
            for (shift in 0 until 64 step 7) {
                if (at == end) malformed()
                val byte = bytes[at++].toLong()
                // The tenth byte only has room for the last bit.
                if (shift == 63 && byte !in 0L..1L) malformed()
                value = value or (byte and 0x7F shl shift)
                if (byte >= 0) return value
            }
            malformed()
        }

        private fun malformed(): Nothing = throw MalformedJsonException("not a valid protobuf frame")
    }

    private const val VARINT = 0
    private const val FIXED64 = 1
    private const val BYTES = 2
    private const val FIXED32 = 5

    internal enum class Kind { TEXT, NUMBER, FLAG, JSON, MESSAGE }

    /** [key] is the name in JSON. */
    internal class Field(val number: Int, val key: String, val kind: Kind, val message: Message? = null, val maxDepth: Int = 0)
    internal class Message(val name: String, vararg val fields: Field) {
        val byKey = fields.groupBy { it.key }
    }

    private fun text(number: Int, key: String) = Field(number, key, Kind.TEXT)
    private fun number(number: Int, key: String) = Field(number, key, Kind.NUMBER)
    private fun flag(number: Int, key: String) = Field(number, key, Kind.FLAG)
    private fun message(number: Int, key: String, message: Message) = Field(number, key, Kind.MESSAGE, message)
    private fun json(number: Int, key: String, maxDepth: Int) = Field(number, key, Kind.JSON, maxDepth = maxDepth)

    private val PAYLOAD = Message("Payload", text(1, "encoding"), json(2, "data", ContractLimits.MAX_JSON_DEPTH))
    private val FILTER = Message("Filter", text(1, "serviceId"), text(2, "capabilityId"))
    private val JOB = Message("JobRef", text(1, "serviceId"), text(2, "jobId"), text(3, "queryCapability"))
    private val SESSION = Message(
        "SessionRef", text(1, "serviceId"), text(2, "id"), text(3, "closeCapability"), text(4, "expiresAt"),
    )
    private val SUBSCRIPTION = Message(
        "SubscriptionRef", text(1, "serviceId"), text(2, "subscriptionId"), text(3, "closeCapability"), text(4, "expiresAt"),
    )
    private val ERROR = Message("Error", text(1, "code"), text(2, "message"), text(3, "execution"))
    private val REQUEST = Message(
        "Request",
        text(1, "requestId"), text(2, "protocolVersion"), text(3, "deadline"), text(4, "sessionId"), text(5, "projectId"),
        text(6, "serviceId"), text(7, "capabilityId"), text(8, "capabilityVersion"), text(9, "idempotencyKey"),
        message(10, "payload", PAYLOAD), text(11, "targetRequestId"), message(12, "jobRef", JOB), message(13, "filter", FILTER),
        text(14, "detail"), flag(15, "refresh"), flag(16, "diagnostics"),
    )
    private val RESPONSE = Message(
        "Response",
        text(1, "requestId"), text(2, "status"),
        // The first one that fits is used.
        message(3, "result", PAYLOAD), json(4, "result", ContractLimits.MAX_ENVELOPE_DEPTH),
        message(5, "jobRef", JOB), message(6, "sessionRef", SESSION), message(7, "subscriptionRef", SUBSCRIPTION), message(8, "error", ERROR),
    )
    private val PROGRESS = Message("Progress", text(1, "requestId"), number(2, "sequence"), message(3, "payload", PAYLOAD))
    private val EVENT = Message(
        "Event",
        text(1, "serviceId"), text(2, "subscriptionId"), number(3, "sequence"), text(4, "cursor"), message(5, "payload", PAYLOAD),
    )
    private val ACK_EVENTS = Message("AckEvents", text(1, "serviceId"), text(2, "subscriptionId"), number(3, "count"))
    private val DROP_SUBSCRIPTION = Message("DropSubscription", text(1, "serviceId"), text(2, "subscriptionId"))
    private val SUBSCRIPTION_CLOSED = Message(
        "SubscriptionClosed", text(1, "serviceId"), text(2, "subscriptionId"), text(3, "reason"), number(4, "lastSequence"),
    )

    /** The keys are the types of frames. */
    internal val FRAME = Message(
        "Frame",
        message(2, Operation.DISCOVER.wire, REQUEST), message(3, Operation.CALL.wire, REQUEST),
        message(4, Operation.GET_HEALTH.wire, REQUEST), message(5, Operation.CANCEL.wire, REQUEST),
        message(6, Frames.RESPONSE, RESPONSE), message(7, Frames.PROGRESS, PROGRESS), message(8, Frames.EVENT, EVENT),
        message(9, Frames.ACK_EVENTS, ACK_EVENTS), message(10, Frames.DROP_SUBSCRIPTION, DROP_SUBSCRIPTION),
        message(11, Frames.SUBSCRIPTION_CLOSED, SUBSCRIPTION_CLOSED),
    )
}
