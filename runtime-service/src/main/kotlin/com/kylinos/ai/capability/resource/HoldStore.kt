package com.kylinos.ai.capability.resource

import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.contract.wireValueOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Persists current holds across Runtime restarts. */
interface HoldStore {
    /**
     * [lost] is true when the record was missing or damaged, or when an earlier process had not yet
     * heard from every Service after such a loss. [holds] may then be incomplete.
     */
    class Initial(val holds: List<Hold>, val lost: Boolean, val awaiting: Set<HoldOwner> = emptySet())

    /** State found at start-up. */
    val initial: Initial

    /** [complete] is false until every Service has reported after a lost record. */
    fun save(holds: List<Hold>, complete: Boolean)

    fun save(holds: List<Hold>, complete: Boolean, awaiting: Set<HoldOwner>) = save(holds, complete)
}

/**
 * Small JSON file holding the boot marker and current holds, without business data.
 *
 * A file is replaced by rename and not synced: it has to survive a Runtime crash, while a reboot
 * changes the boot marker and clears all holds anyway.
 */
class FileHoldStore(private val file: File, private val bootMarker: String) : HoldStore {
    override val initial: HoldStore.Initial = load()

    private fun load(): HoldStore.Initial {
        val lost = HoldStore.Initial(emptyList(), lost = true)
        val bytes = try {
            if (!file.exists()) return lost
            file.inputStream().use { it.readNBytes(ContractLimits.MAX_MESSAGE_BYTES + 1) }
        } catch (e: IOException) {
            return lost
        }
        return try {
            val json = BoundedJson.parseObject(bytes)
            val body = json["record"] as? JsonObject ?: return lost
            if (json.string("sha256") != sha256(BoundedJson.canonical(body))) return lost
            val boot = body.string("boot") ?: return lost
            if (boot != bootMarker) return HoldStore.Initial(emptyList(), lost = false)
            val complete = (body["complete"] as? JsonPrimitive)?.booleanOrNull == true
            val holds = (body["holds"] as? JsonArray ?: return lost).map { decode(it as? JsonObject ?: return lost) }
            val awaiting = if ("awaiting" in body) {
                (body["awaiting"] as? JsonArray ?: return lost).mapTo(mutableSetOf()) { owner(it as? JsonObject ?: return lost) }
            } else emptySet()
            HoldStore.Initial(holds, lost = !complete || awaiting.isNotEmpty(), awaiting)
        } catch (e: MalformedJsonException) {
            lost
        }
    }

    override fun save(holds: List<Hold>, complete: Boolean) = save(holds, complete, emptySet())

    override fun save(holds: List<Hold>, complete: Boolean, awaiting: Set<HoldOwner>) {
        val body = buildJsonObject {
            put("boot", bootMarker)
            put("complete", complete)
            put("holds", buildJsonArray { holds.forEach { add(encode(it)) } })
            if (awaiting.isNotEmpty()) put("awaiting", buildJsonArray {
                awaiting.forEach { add(buildJsonObject { putOwner(it) }) }
            })
        }
        val json = buildJsonObject {
            put("sha256", sha256(BoundedJson.canonical(body)))
            put("record", body)
        }
        val temporary = File(file.path + ".tmp")
        val bytes = json.toUtf8()
        if (bytes.size > ContractLimits.MAX_MESSAGE_BYTES) throw IOException("the hold record exceeds the recovery limit")
        temporary.writeBytes(bytes)
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encode(hold: Hold) = buildJsonObject {
        put("holdId", hold.holdId)
        put("resourceId", hold.resourceId)
        put("callerId", hold.holder.callerId)
        put("sessionId", hold.holder.sessionId)
        putOwner(hold.owner)
        put("state", hold.state.wire)
    }

    private fun JsonObjectBuilder.putOwner(owner: HoldOwner) {
        put("serviceId", owner.serviceId)
        put("package", owner.packageName)
        owner.signerDigest?.let { put("signerDigest", it) }
    }

    private fun owner(json: JsonObject) = HoldOwner(
        json.string("serviceId") ?: throw MalformedJsonException("serviceId is missing"),
        json.string("package") ?: throw MalformedJsonException("package is missing"),
        if ("signerDigest" in json) json.string("signerDigest")?.takeIf { it.isNotBlank() }
            ?: throw MalformedJsonException("signerDigest is invalid") else null,
    )

    private fun decode(json: JsonObject): Hold {
        fun field(name: String) = json.string(name) ?: throw MalformedJsonException("$name is missing")
        val owner = owner(json)
        return Hold(
            field("holdId"), field("resourceId"), Holder(field("callerId"), field("sessionId")),
            owner.serviceId, owner.packageName,
            wireValueOrNull<HoldState>(field("state")) ?: throw MalformedJsonException("state is invalid"),
            owner.signerDigest,
        )
    }
}
