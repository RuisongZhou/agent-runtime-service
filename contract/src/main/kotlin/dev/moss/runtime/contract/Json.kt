package dev.moss.runtime.contract

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Bounded JSON helpers. Input from another process is parsed only through this object. */
object BoundedJson {
    fun parse(bytes: ByteArray, maxBytes: Int = ContractLimits.MAX_MESSAGE_BYTES): JsonElement {
        if (bytes.size > maxBytes) throw MalformedJsonException("message exceeds $maxBytes bytes")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw MalformedJsonException("not valid UTF-8")
        }
        requireDepth(text)
        return try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw MalformedJsonException("not valid JSON")
        }
    }

    fun parseObject(bytes: ByteArray, maxBytes: Int = ContractLimits.MAX_MESSAGE_BYTES): JsonObject =
        parse(bytes, maxBytes) as? JsonObject ?: throw MalformedJsonException("expected a JSON object")

    /** Checked before parsing because the parser recurses. */
    private fun requireDepth(text: String) {
        var depth = 0
        var inString = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> if (++depth > ContractLimits.MAX_JSON_DEPTH) throw MalformedJsonException("nesting is too deep")
                '}', ']' -> depth--
            }
            i++
        }
    }

    /** Stable text with sorted keys, used for digests. */
    fun canonical(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { "${JsonPrimitive(it.key)}:${canonical(it.value)}" }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
        else -> element.toString()
    }

    fun countNodes(element: JsonElement): Int = when (element) {
        is JsonObject -> 1 + element.values.sumOf { countNodes(it) }
        is JsonArray -> 1 + element.sumOf { countNodes(it) }
        else -> 1
    }
}

class MalformedJsonException(message: String) : Exception(message)

fun JsonElement.toUtf8(): ByteArray = toString().toByteArray(Charsets.UTF_8)

/** Null when the key is absent or not a string. */
fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
