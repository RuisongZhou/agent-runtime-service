package com.kylinos.ai.capability.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Checks arguments against the structural part of JSON Schema 2020-12: type, enum, const, required,
 * properties, additionalProperties, items, anyOf, oneOf, allOf, local $ref and the size and range
 * limits. Other keywords are ignored, so a Service still has to check its business rules.
 */
class JsonSchema(private val root: JsonObject) {
    /** Description of the first violation, or null. Names fields but never repeats their values. */
    fun firstProblem(value: JsonElement): String? = check(root, value, "$", 0)

    private fun check(schema: JsonElement?, value: JsonElement, path: String, depth: Int): String? {
        if (depth > MAX_DEPTH) return "$path is nested too deeply"
        if (schema is JsonPrimitive) return if (schema.booleanOrNull == false) "$path is not allowed" else null
        if (schema !is JsonObject) return null

        (schema["\$ref"] as? JsonPrimitive)?.let { ref ->
            val target = resolve(ref.content) ?: return "$path uses an unknown schema reference"
            check(target, value, path, depth + 1)?.let { return it }
        }
        types(schema["type"])?.let { types ->
            if (types.none { matches(it, value) }) return "$path must be ${types.joinToString(" or ")}"
        }
        (schema["enum"] as? JsonArray)?.let { if (value !in it) return "$path has a value that is not listed" }
        schema["const"]?.let { if (value != it) return "$path has an unexpected value" }

        when (value) {
            is JsonObject -> checkObject(schema, value, path, depth)
            is JsonArray -> checkArray(schema, value, path, depth)
            is JsonNull -> null
            is JsonPrimitive -> if (value.isString) checkString(schema, value.content, path) else checkNumber(schema, value, path)
        }?.let { return it }

        (schema["allOf"] as? JsonArray)?.forEach { part -> check(part, value, path, depth + 1)?.let { return it } }
        (schema["anyOf"] as? JsonArray)?.let { parts ->
            if (parts.none { check(it, value, path, depth + 1) == null }) return "$path matches none of the alternatives"
        }
        (schema["oneOf"] as? JsonArray)?.let { parts ->
            if (parts.count { check(it, value, path, depth + 1) == null } != 1) return "$path must match exactly one alternative"
        }
        return null
    }

    private fun checkObject(schema: JsonObject, value: JsonObject, path: String, depth: Int): String? {
        (schema["required"] as? JsonArray)?.forEach { name ->
            val key = (name as JsonPrimitive).content
            if (key !in value) return "$path.$key is required"
        }
        val properties = schema["properties"] as? JsonObject
        for ((key, item) in value) {
            val property = properties?.get(key) ?: schema["additionalProperties"] ?: continue
            check(property, item, "$path.$key", depth + 1)?.let { return it }
        }
        return null
    }

    private fun checkArray(schema: JsonObject, value: JsonArray, path: String, depth: Int): String? {
        limit(schema, "minItems")?.let { if (value.size < it) return "$path needs at least $it items" }
        limit(schema, "maxItems")?.let { if (value.size > it) return "$path allows at most $it items" }
        val items = schema["items"] ?: return null
        value.forEachIndexed { index, item -> check(items, item, "$path[$index]", depth + 1)?.let { return it } }
        return null
    }

    private fun checkString(schema: JsonObject, value: String, path: String): String? {
        val length = value.codePointCount(0, value.length)
        limit(schema, "minLength")?.let { if (length < it) return "$path needs at least $it characters" }
        limit(schema, "maxLength")?.let { if (length > it) return "$path allows at most $it characters" }
        return null
    }

    private fun checkNumber(schema: JsonObject, value: JsonPrimitive, path: String): String? {
        val number = value.content.toBigDecimalOrNull() ?: return null
        fun bound(key: String) = (schema[key] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        bound("minimum")?.let { if (number < it) return "$path must be at least $it" }
        bound("maximum")?.let { if (number > it) return "$path must be at most $it" }
        bound("exclusiveMinimum")?.let { if (number <= it) return "$path must be greater than $it" }
        bound("exclusiveMaximum")?.let { if (number >= it) return "$path must be less than $it" }
        return null
    }

    private fun limit(schema: JsonObject, key: String): Int? = (schema[key] as? JsonPrimitive)?.intOrNull

    private fun types(type: JsonElement?): List<String>? = when (type) {
        is JsonArray -> type.map { (it as JsonPrimitive).content }
        is JsonPrimitive -> listOf(type.content)
        else -> null
    }

    private fun matches(type: String, value: JsonElement): Boolean = when (type) {
        "object" -> value is JsonObject
        "array" -> value is JsonArray
        "null" -> value is JsonNull
        "string" -> value is JsonPrimitive && value.isString
        "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
        "number" -> number(value) != null
        "integer" -> number(value)?.stripTrailingZeros()?.let { it.scale() <= 0 } == true
        else -> false
    }

    private fun number(value: JsonElement) =
        (value as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.toBigDecimalOrNull()

    private fun resolve(reference: String): JsonElement? {
        if (reference == "#") return root
        if (!reference.startsWith("#/")) return null
        return reference.removePrefix("#/").split('/').fold(root as JsonElement?) { node, token ->
            (node as? JsonObject)?.get(token.replace("~1", "/").replace("~0", "~"))
        }
    }

    private companion object {
        private const val MAX_DEPTH = 64
    }
}
