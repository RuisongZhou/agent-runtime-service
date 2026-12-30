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
import kotlinx.serialization.json.put

/** Static declaration shipped inside a Service APK. */
data class ServiceDeclaration(
    val serviceId: String,
    val serviceVersion: String,
    val spiVersion: ContractVersion,
    val name: String,
    val description: String?,
    val capabilities: List<CapabilityDeclaration>,
    /** Capabilities left out because they use something this contract version does not know. */
    val isolated: List<IsolatedCapability>,
) {
    /** Highest declared version of the capability that can serve the request. */
    fun find(capabilityId: String, version: ContractVersion): CapabilityDeclaration? =
        capabilities.firstOrNull { it.id == capabilityId && it.version.serves(version) }
}

data class IsolatedCapability(val id: String, val version: String, val reason: String)

data class CapabilityDeclaration(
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
    fun summary(): JsonObject = buildJsonObject { putCommon() }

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
fun interface PackageFiles {
    /** Must stop reading and throw [DescriptorException] when the file is larger than [maxBytes]. */
    fun read(path: String, maxBytes: Int): ByteArray?
}

/** Parses and validates descriptors. Used by the Runtime on discovery and by the Service SDK at build time. */
class DescriptorParser(private val files: PackageFiles) {
    fun parse(path: String): ServiceDeclaration {
        requirePackagePath(path)
        val json = readObject(path, ContractLimits.MAX_DESCRIPTOR_BYTES)
        val descriptorVersion = json.version("descriptorVersion")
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
            val resource = capability.optionalString("exclusiveResource")
            val parsed = parseCapability(id, version, capability, directory, resource)
            if (resource != null && resource !in ContractNames.KNOWN_RESOURCES) {
                isolated += IsolatedCapability(id, version.toString(), "unknown exclusiveResource $resource")
            } else {
                accepted += parsed
            }
        }
        return ServiceDeclaration(
            serviceId = json.id("serviceId"),
            serviceVersion = json.text("serviceVersion"),
            spiVersion = json.version("spiVersion"),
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
        resource: String?,
    ): CapabilityDeclaration {
        val encoding = json.text("encoding")
        if (encoding != ContractNames.ENCODING_JSON) throw DescriptorException("$id: encoding $encoding is not supported")
        val input = readSchema(directory, json.text("inputSchema"))
        val output = json.optionalString("outputSchema")?.let { readSchema(directory, it) }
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
            exclusiveResource = resource,
            details = when (val value = json["details"]) {
                null, JsonNull -> null
                else -> value as? JsonObject ?: throw DescriptorException("$id: details must be an object")
            },
            contractDigest = sha256(BoundedJson.canonical(resolved)),
        )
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
        return wireValueOrNull<E>(text) ?: throw DescriptorException("$key has the unknown value $text")
    }

    private fun JsonObject.combines(): List<InteractionMode> {
        val array = when (val value = this["combines"]) {
            null, JsonNull -> return emptyList()
            else -> value as? JsonArray ?: throw DescriptorException("combines must be an array")
        }
        return array.map { item ->
            wireValueOrNull<InteractionMode>((item as? JsonPrimitive)?.content)
                ?: throw DescriptorException("combines has the unknown value $item")
        }
    }

    private companion object {
        val PATH = Regex("[A-Za-z0-9_./-]{1,256}")
        val REFERENCE_KEYS = setOf("\$ref", "\$dynamicRef", "\$recursiveRef")
    }
}

fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
