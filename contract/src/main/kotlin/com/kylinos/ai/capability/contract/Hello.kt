package com.kylinos.ai.capability.contract

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sent by a client when it opens a connection. [renewAccess] is for apps the user has to allow: it asks the
 * user again after a refusal, so send it only when the user wants that.
 */
@InternalCapabilityApi
data class Hello(val protocolVersions: List<String>, val client: String, val renewAccess: Boolean = false) {
    fun toJson(): JsonObject = buildJsonObject {
        put("protocolVersions", buildJsonArray { protocolVersions.forEach { add(JsonPrimitive(it)) } })
        put("client", client)
        if (renewAccess) put("renewAccess", true)
    }

    @InternalCapabilityApi
    companion object {
        fun fromJson(json: JsonObject): Hello {
            val versions = (json["protocolVersions"] as? JsonArray)
                ?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw MalformedJsonException("protocolVersions is invalid") }
                ?: throw MalformedJsonException("protocolVersions is missing")
            val client = json.string("client")?.take(ContractLimits.MAX_ID_LENGTH) ?: throw MalformedJsonException("client is missing")
            return Hello(versions, client, (json["renewAccess"] as? JsonPrimitive)?.booleanOrNull == true)
        }
    }
}

/** Answer to [Hello]. A new instanceId invalidates everything cached from the previous Runtime. */
data class Welcome @InternalCapabilityApi constructor(
    val protocolVersion: String,
    val instanceId: String,
    val buildId: String,
    val catalogRevision: String,
    val maxInFlight: Int,
    /** Host clock. Guests derive deadlines from it because their own clock may differ. */
    val time: Instant,
) {
    @InternalCapabilityApi
    fun toJson(): JsonObject = buildJsonObject {
        put("protocolVersion", protocolVersion)
        put("instanceId", instanceId)
        put("buildId", buildId)
        put("catalogRevision", catalogRevision)
        put("maxInFlight", maxInFlight)
        put("maxMessageBytes", ContractLimits.MAX_MESSAGE_BYTES)
        put("time", time.toString())
    }

    companion object {
        @InternalCapabilityApi
        fun fromJson(json: JsonObject): Welcome = Welcome(
            protocolVersion = json.string("protocolVersion") ?: throw MalformedJsonException("protocolVersion is missing"),
            instanceId = json.string("instanceId") ?: throw MalformedJsonException("instanceId is missing"),
            buildId = json.string("buildId") ?: throw MalformedJsonException("buildId is missing"),
            catalogRevision = json.string("catalogRevision") ?: throw MalformedJsonException("catalogRevision is missing"),
            maxInFlight = (json["maxInFlight"] as? JsonPrimitive)?.content?.toIntOrNull() ?: throw MalformedJsonException("maxInFlight is missing"),
            time = json.string("time")?.let(Instant::parse) ?: throw MalformedJsonException("time is missing"),
        )
    }
}
