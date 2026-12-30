package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.DescriptorException
import com.kylinos.ai.capability.contract.DescriptorParser
import com.kylinos.ai.capability.contract.InteractionMode
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.ServiceDeclaration
import com.kylinos.ai.capability.contract.SessionRequirement
import com.kylinos.ai.capability.contract.UserInteraction
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Generates the static descriptor of a Service. Run it from a build step or a unit test. */
class DescriptorBuilder(
    private val serviceId: String,
    private val serviceVersion: String,
    private val name: String,
    private val description: String? = null,
) {
    private val capabilities = mutableListOf<JsonObject>()

    /** [inputSchema] and [outputSchema] are paths relative to the descriptor. */
    fun capability(
        id: String,
        version: String,
        name: String,
        mode: InteractionMode,
        inputSchema: String,
        outputSchema: String? = null,
        description: String? = null,
        combines: List<InteractionMode> = emptyList(),
        session: SessionRequirement = SessionRequirement.NONE,
        retryPolicy: RetryPolicy = RetryPolicy.UNSAFE,
        cancellable: Boolean = false,
        interaction: UserInteraction = UserInteraction.NONE,
        exclusiveResource: String? = null,
        details: JsonObject? = null,
    ) = apply {
        capabilities += buildJsonObject {
            put("id", id)
            put("version", version)
            put("name", name)
            description?.let { put("description", it) }
            put("encoding", ContractNames.ENCODING_JSON)
            put("inputSchema", inputSchema)
            outputSchema?.let { put("outputSchema", it) }
            put("mode", mode.wire)
            if (combines.isNotEmpty()) put("combines", buildJsonArray { combines.forEach { add(JsonPrimitive(it.wire)) } })
            put("session", session.wire)
            put("retryPolicy", retryPolicy.wire)
            put("cancellable", cancellable)
            put("interaction", interaction.wire)
            exclusiveResource?.let { put("exclusiveResource", it) }
            details?.let { put("details", it) }
        }
    }

    fun build(): JsonObject = buildJsonObject {
        put("descriptorVersion", ContractVersion.DESCRIPTOR.toString())
        put("serviceId", serviceId)
        put("serviceVersion", serviceVersion)
        put("spiVersion", ContractVersion.SPI.toString())
        put("name", name)
        description?.let { put("description", it) }
        put("capabilities", buildJsonArray { capabilities.forEach(::add) })
    }

    fun writeTo(file: File) {
        file.writeText(PRETTY.encodeToString(JsonObject.serializer(), build()) + "\n")
    }

    companion object {
        private val PRETTY = Json { prettyPrint = true }

        /**
         * Validates packaged files exactly as the Runtime will. Call it from a unit test of the
         * Service. Throws [DescriptorException] with the reason.
         */
        fun validate(assetsDirectory: File, path: String): ServiceDeclaration =
            DescriptorParser { name, maxBytes ->
                File(assetsDirectory, name).takeIf(File::isFile)?.readBytes()?.also {
                    if (it.size > maxBytes) throw DescriptorException("$name exceeds $maxBytes bytes")
                }
            }.parse(path)
    }
}
