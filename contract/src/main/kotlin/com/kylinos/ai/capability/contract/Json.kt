package com.kylinos.ai.capability.contract

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * Bounded JSON helpers. Input from another process is parsed only through this object, which is
 * stricter than the library: whatever it accepts is valid for every other JSON parser as well, and
 * does not grow when it is written again.
 */
@InternalCapabilityApi
object BoundedJson {
    private val NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

    fun parse(
        bytes: ByteArray,
        maxBytes: Int = ContractLimits.MAX_MESSAGE_BYTES,
        maxDepth: Int = ContractLimits.MAX_JSON_DEPTH,
    ): JsonElement {
        if (bytes.size > maxBytes) throw MalformedJsonException("message exceeds $maxBytes bytes")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw MalformedJsonException("not valid UTF-8")
        }
        requireStructure(text, maxDepth)
        val element = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw MalformedJsonException("not valid JSON")
        }
        requireLiterals(element)
        return element
    }

    fun parseObject(
        bytes: ByteArray,
        maxBytes: Int = ContractLimits.MAX_MESSAGE_BYTES,
        maxDepth: Int = ContractLimits.MAX_JSON_DEPTH,
    ): JsonObject = parse(bytes, maxBytes, maxDepth) as? JsonObject ?: throw MalformedJsonException("expected a JSON object")

    /**
     * For content that is only passed on. It is checked as strictly as by [parse], but keeps its text instead of being
     * taken apart and written again, which is most of the work of a large call. What the quick check refuses is left
     * to [parse], which mends it or says what is wrong.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun raw(
        bytes: ByteArray,
        maxBytes: Int = ContractLimits.MAX_MESSAGE_BYTES,
        maxDepth: Int = ContractLimits.MAX_JSON_DEPTH,
    ): JsonElement {
        if (bytes.size > maxBytes || !JsonText(bytes, maxDepth).isValid()) return parse(bytes, maxBytes, maxDepth)
        val text = bytes.toString(Charsets.UTF_8)
        return if (text == "null") JsonNull else JsonUnquotedLiteral(text)
    }

    fun depth(element: JsonElement): Int = when (element) {
        is JsonObject -> 1 + (element.values.maxOfOrNull(::depth) ?: 0)
        is JsonArray -> 1 + (element.maxOfOrNull(::depth) ?: 0)
        else -> 0
    }

    /** The library passes unquoted words such as NaN through as literals. */
    private fun requireLiterals(element: JsonElement) {
        when (element) {
            is JsonObject -> element.values.forEach(::requireLiterals)
            is JsonArray -> element.forEach(::requireLiterals)
            is JsonPrimitive -> {
                val valid = element.isString || element.content in KEYWORDS || NUMBER.matches(element.content)
                if (!valid) throw MalformedJsonException("not valid JSON")
            }
        }
    }

    private val KEYWORDS = setOf("true", "false", "null")

    /** Checked before parsing because the parser recurses. Control characters would be escaped and grow. */
    private fun requireStructure(text: String, maxDepth: Int) {
        var depth = 0
        var inString = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c < ' ') throw MalformedJsonException("control character in a string")
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> if (++depth > maxDepth) throw MalformedJsonException("nesting is too deep")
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

@InternalCapabilityApi
class MalformedJsonException(message: String) : Exception(message)

@InternalCapabilityApi
fun JsonElement.toUtf8(): ByteArray = toString().toByteArray(Charsets.UTF_8)

/** Null when the key is absent or not a string. */
@InternalCapabilityApi
fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
