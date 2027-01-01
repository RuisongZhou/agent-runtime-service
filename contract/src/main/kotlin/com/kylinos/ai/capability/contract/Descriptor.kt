package com.kylinos.ai.capability.contract

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Static declaration shipped inside a Service APK. */
data class ServiceDeclaration @InternalCapabilityApi constructor(
    val serviceId: String,
    val serviceVersion: String,
    val name: String,
    val description: String?,
    val capabilities: List<CapabilityDeclaration>,
    /** Capabilities left out because they use a value this contract version does not know. */
    val isolated: List<IsolatedCapability>,
) {
    /** Highest declared version of the capability that can serve the request. */
    fun find(capabilityId: String, version: ContractVersion): CapabilityDeclaration? =
        capabilities.firstOrNull { it.id == capabilityId && it.version.serves(version) }
}

data class IsolatedCapability @InternalCapabilityApi constructor(val id: String, val version: String, val reason: String)

data class CapabilityDeclaration @InternalCapabilityApi constructor(
    val id: String,
    val version: ContractVersion,
    val name: String,
    val description: String?,
    val encoding: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject?,
    val mode: InteractionMode,
    val combines: List<InteractionMode>,
    val session: SessionRequirement,
    val retryPolicy: RetryPolicy,
    val cancellable: Boolean,
    val interaction: UserInteraction,
    val exclusiveResource: String?,
    /** Free-form limits, retention and recovery notes published with the detail view. */
    val details: JsonObject?,
    /** Digest of the canonical declaration including resolved schemas. */
    val contractDigest: String,
) {
    @InternalCapabilityApi
    fun summary(): JsonObject = buildJsonObject { putCommon() }

    @InternalCapabilityApi
    fun detail(): JsonObject = buildJsonObject {
        putCommon()
        put("inputSchema", inputSchema)
        outputSchema?.let { put("outputSchema", it) }
        details?.let { put("details", it) }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putCommon() {
        put("capabilityId", id)
        put("capabilityVersion", version.toString())
        put("name", name)
        description?.let { put("description", it) }
        put("mode", mode.wire)
        if (combines.isNotEmpty()) put("combines", buildJsonArray { combines.forEach { add(JsonPrimitive(it.wire)) } })
        put("session", session.wire)
        put("encoding", encoding)
        put("retryPolicy", retryPolicy.wire)
        put("cancellable", cancellable)
        put("interaction", interaction.wire)
        exclusiveResource?.let { put("exclusiveResource", it) }
    }
}

class DescriptorException(message: String) : Exception(message)

/** Reads a file of the package that owns the descriptor. Returns null when it does not exist. */
@InternalCapabilityApi
fun interface PackageFiles {
    /** Must stop reading and throw [DescriptorException] when the file is larger than [maxBytes]. */
    fun read(path: String, maxBytes: Int): ByteArray?
}

/**
 * Parses and validates descriptors. Used by the Runtime on discovery and by the Service SDK at build time.
 *
 * A descriptor may have been written for a newer contract. Unknown fields are ignored, and a capability with an
 * unknown value is left out while the others stay usable. A [strict] parser refuses both, so that a developer
 * learns about typing errors.
 */
@InternalCapabilityApi
class DescriptorParser(private val strict: Boolean = false, private val files: PackageFiles) {
    private class UnknownValueException(message: String) : Exception(message)

    fun parse(path: String): ServiceDeclaration {
        requirePackagePath(path)
        val json = readObject(path, ContractLimits.MAX_DESCRIPTOR_BYTES)
        requireKnownFields(json, SERVICE_FIELDS, "the Service")
        val descriptorVersion = if (json.optionalString("descriptorVersion") == null) ContractVersion.DESCRIPTOR else json.version("descriptorVersion")
        if (descriptorVersion.major != ContractVersion.DESCRIPTOR.major) {
            throw DescriptorException("descriptorVersion $descriptorVersion is not supported")
        }
        val items = json["capabilities"] as? JsonArray ?: throw DescriptorException("capabilities must be an array")
        if (items.isEmpty()) throw DescriptorException("capabilities is empty")
        if (items.size > ContractLimits.MAX_CAPABILITIES) throw DescriptorException("too many capabilities")

        val directory = path.substringBeforeLast('/', "")
        val accepted = mutableListOf<CapabilityDeclaration>()
        val isolated = mutableListOf<IsolatedCapability>()
        val seen = mutableSetOf<Pair<String, Int>>()
        for (item in items) {
            val capability = item as? JsonObject ?: throw DescriptorException("capability must be an object")
            val id = capability.id("id")
            val version = capability.version("version")
            if (!seen.add(id to version.major)) throw DescriptorException("capability $id declares major version ${version.major} twice")
            requireKnownFields(capability, CAPABILITY_FIELDS, id)
            try {
                accepted += parseCapability(id, version, capability, directory)
            } catch (e: UnknownValueException) {
                if (strict) throw DescriptorException("$id: ${e.message}")
                isolated += IsolatedCapability(id, version.toString(), e.message!!)
            }
        }
        return ServiceDeclaration(
            serviceId = json.id("serviceId"),
            serviceVersion = json.text("serviceVersion"),
            name = json.text("name"),
            description = json.optionalString("description"),
            capabilities = accepted.sortedWith(compareBy<CapabilityDeclaration> { it.id }.thenByDescending { it.version }),
            isolated = isolated,
        )
    }

    private fun parseCapability(
        id: String,
        version: ContractVersion,
        json: JsonObject,
        directory: String,
    ): CapabilityDeclaration {
        val encoding = json.text("encoding")
        if (encoding != ContractNames.ENCODING_JSON) throw unknown("encoding", encoding)
        val input = readSchema(directory, json.text("inputSchema"))
        val output = json.optionalString("outputSchema")?.let { readSchema(directory, it) }
        requireFileMarkers(id, input, output)
        val resolved = JsonObject(json + buildMap<String, JsonElement> {
            put("inputSchema", input)
            output?.let { put("outputSchema", it) }
        })
        return CapabilityDeclaration(
            id = id,
            version = version,
            name = json.text("name"),
            description = json.optionalString("description"),
            encoding = encoding,
            inputSchema = input,
            outputSchema = output,
            mode = json.choice<InteractionMode>("mode") ?: throw DescriptorException("$id: mode is missing"),
            combines = json.combines(),
            session = json.choice<SessionRequirement>("session") ?: SessionRequirement.NONE,
            // An undeclared policy must never be treated as retryable.
            retryPolicy = json.choice<RetryPolicy>("retryPolicy") ?: RetryPolicy.UNSAFE,
            cancellable = json.flag("cancellable"),
            interaction = json.choice<UserInteraction>("interaction") ?: UserInteraction.NONE,
            exclusiveResource = json.optionalString("exclusiveResource")?.also {
                if (it !in ContractNames.KNOWN_RESOURCES) throw unknown("exclusiveResource", it)
            },
            details = when (val value = json["details"]) {
                null, JsonNull -> null
                else -> value as? JsonObject ?: throw DescriptorException("$id: details must be an object")
            },
            contractDigest = sha256(BoundedJson.canonical(resolved)),
        )
    }

    private fun unknown(field: String, value: String) = UnknownValueException("$field has the unknown value ${value.take(MAX_ECHO_LENGTH)}")

    private fun requireKnownFields(json: JsonObject, known: Set<String>, owner: String) {
        if (!strict) return
        val unknown = json.keys - known
        if (unknown.isNotEmpty()) throw DescriptorException("$owner has unknown fields: ${unknown.joinToString()}")
    }

    private fun readSchema(directory: String, reference: String): JsonObject {
        requirePackagePath(reference)
        val path = if (directory.isEmpty()) reference else "$directory/$reference"
        val schema = readObject(path, ContractLimits.MAX_SCHEMA_BYTES)
        if (BoundedJson.countNodes(schema) > ContractLimits.MAX_SCHEMA_NODES) throw DescriptorException("$reference is too complex")
        requireLocalReferences(schema, reference)
        return schema
    }

    private fun readObject(path: String, maxBytes: Int): JsonObject {
        val bytes = files.read(path, maxBytes) ?: throw DescriptorException("$path does not exist")
        return try {
            BoundedJson.parseObject(bytes, maxBytes)
        } catch (e: MalformedJsonException) {
            throw DescriptorException("$path: ${e.message}")
        }
    }

    /** References resolve inside the package only: no URLs, absolute paths or parent directories. */
    private fun requirePackagePath(path: String) {
        val valid = PATH.matches(path) && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
        if (!valid) throw DescriptorException("$path is not a path inside the package")
    }

    private fun requireLocalReferences(element: JsonElement, file: String) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                val target = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (key in REFERENCE_KEYS && target != null && !target.startsWith("#")) {
                    throw DescriptorException("$file: $key must stay inside the schema")
                }
                requireLocalReferences(value, file)
            }
            is JsonArray -> element.forEach { requireLocalReferences(it, file) }
            else -> Unit
        }
    }

    /** Everybody who handles calls looks for file parameters, so there are only two simple places for the marker. */
    private fun requireFileMarkers(id: String, input: JsonObject, output: JsonObject?) {
        val name = ContractNames.SCHEMA_FILE
        val markers = (input["properties"] as? JsonObject).orEmpty().values.mapNotNull { FileRules.marked(it)?.get(name) }
        if (countFileMarkers(input) + (output?.let { countFileMarkers(it) } ?: 0) != markers.size) {
            throw DescriptorException("$id: $name is only allowed at a string parameter, or at the items of an array of strings")
        }
        for (marker in markers) {
            if (marker !is JsonObject) throw DescriptorException("$id: $name must be an object")
            requireKnownFields(marker, setOf("accept", "maxSize"), "$id: $name")
            val accept = marker["accept"]
            val valid = accept == null || accept is JsonArray && accept.isNotEmpty() && accept.all { it is JsonPrimitive && it.isString && ACCEPT.matches(it.content) }
            if (!valid) throw DescriptorException("$id: accept lists extensions such as .docx or media types such as image/*")
            val size = marker["maxSize"] ?: continue
            if (size !is JsonPrimitive || size.isString || (size.longOrNull ?: 0) <= 0) throw DescriptorException("$id: maxSize must be a number of bytes")
        }
    }

    /** With [names] the keys are names that the Service chose, not keywords. */
    private fun countFileMarkers(element: JsonElement, names: Boolean = false): Int = when (element) {
        is JsonObject -> element.entries.sumOf { (key, value) ->
            when {
                names -> countFileMarkers(value)
                key == ContractNames.SCHEMA_FILE -> 1
                key in VALUE_KEYS -> 0
                else -> countFileMarkers(value, names = key in NAMING_KEYS)
            }
        }
        is JsonArray -> element.sumOf { countFileMarkers(it) }
        else -> 0
    }

    private fun JsonObject.optionalString(key: String): String? = when (val value = this[key]) {
        null, JsonNull -> null
        else -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw DescriptorException("$key must be a string")
    }

    private fun JsonObject.text(key: String): String =
        optionalString(key)?.takeIf { it.isNotBlank() } ?: throw DescriptorException("$key is missing")

    private fun JsonObject.id(key: String): String =
        text(key).also { if (!EnvelopeCodec.isValidId(it)) throw DescriptorException("$key is invalid") }

    private fun JsonObject.version(key: String): ContractVersion =
        ContractVersion.parse(text(key)) ?: throw DescriptorException("$key is not a version")

    private fun JsonObject.flag(key: String): Boolean = when (val value = this[key]) {
        null, JsonNull -> false
        else -> (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: throw DescriptorException("$key must be a boolean")
    }

    private inline fun <reified E> JsonObject.choice(key: String): E? where E : Enum<E>, E : WireEnum {
        val text = optionalString(key) ?: return null
        return wireValueOrNull<E>(text) ?: throw unknown(key, text)
    }

    private fun JsonObject.combines(): List<InteractionMode> {
        val array = when (val value = this["combines"]) {
            null, JsonNull -> return emptyList()
            else -> value as? JsonArray ?: throw DescriptorException("combines must be an array")
        }
        return array.map { item ->
            val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw DescriptorException("combines must contain strings")
            wireValueOrNull<InteractionMode>(text) ?: throw unknown("combines", text)
        }
    }

    private companion object {
        val PATH = Regex("[A-Za-z0-9_./-]{1,256}")
        const val MAX_ECHO_LENGTH = 64
        val SERVICE_FIELDS = setOf("descriptorVersion", "serviceId", "serviceVersion", "name", "description", "capabilities")
        val CAPABILITY_FIELDS = setOf(
            "id", "version", "name", "description", "encoding", "inputSchema", "outputSchema", "mode", "combines",
            "session", "retryPolicy", "cancellable", "interaction", "exclusiveResource", "details",
        )
        val ACCEPT = Regex("""\.[A-Za-z0-9._+-]{1,32}|[a-z]+/(\*|[A-Za-z0-9.+-]{1,80})""")

        /** Keywords with arbitrary values, and keywords with schemas by name. */
        val VALUE_KEYS = setOf("const", "enum", "default", "examples")
        val NAMING_KEYS = setOf("properties", "patternProperties", "dependentSchemas", "\$defs", "definitions")
        val REFERENCE_KEYS = setOf("\$ref", "\$dynamicRef", "\$recursiveRef")
    }
}

@InternalCapabilityApi
fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

@InternalCapabilityApi
fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
