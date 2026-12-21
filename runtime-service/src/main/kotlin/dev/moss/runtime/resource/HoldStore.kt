package dev.moss.runtime.resource

import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.HoldState
import dev.moss.runtime.contract.MalformedJsonException
import dev.moss.runtime.contract.sha256
import dev.moss.runtime.contract.string
import dev.moss.runtime.contract.toUtf8
import dev.moss.runtime.contract.wireValueOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
    class Initial(val holds: List<Hold>, val lost: Boolean)

    /** State found at start-up. */
    val initial: Initial

    /** [complete] is false until every Service has reported after a lost record. */
    fun save(holds: List<Hold>, complete: Boolean)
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
            file.readBytes()
        } catch (e: IOException) {
            return lost
        }
        return try {
            val json = BoundedJson.parseObject(bytes)
            val body = json["record"] as? JsonObject ?: return lost
            if (json.string("sha256") != sha256(BoundedJson.canonical(body))) return lost
            if (body.string("boot") != bootMarker) return HoldStore.Initial(emptyList(), lost = false)
            val complete = (body["complete"] as? JsonPrimitive)?.booleanOrNull == true
            HoldStore.Initial((body["holds"] as JsonArray).map { decode(it as JsonObject) }, lost = !complete)
        } catch (e: MalformedJsonException) {
            lost
        }
    }

    override fun save(holds: List<Hold>, complete: Boolean) {
        val body = buildJsonObject {
            put("boot", bootMarker)
            put("complete", complete)
            put("holds", buildJsonArray { holds.forEach { add(encode(it)) } })
        }
        val json = buildJsonObject {
            put("sha256", sha256(BoundedJson.canonical(body)))
            put("record", body)
        }
        val temporary = File(file.path + ".tmp")
        temporary.writeBytes(json.toUtf8())
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encode(hold: Hold) = buildJsonObject {
        put("holdId", hold.holdId)
        put("resourceId", hold.resourceId)
        put("callerId", hold.holder.callerId)
        put("sessionId", hold.holder.sessionId)
        put("serviceId", hold.serviceId)
        put("package", hold.packageName)
        put("state", hold.state.wire)
    }

    private fun decode(json: JsonObject): Hold {
        fun field(name: String) = json.string(name) ?: throw MalformedJsonException("$name is missing")
        return Hold(
            field("holdId"), field("resourceId"), Holder(field("callerId"), field("sessionId")),
            field("serviceId"), field("package"),
            wireValueOrNull<HoldState>(field("state")) ?: throw MalformedJsonException("state is invalid"),
        )
    }
}
