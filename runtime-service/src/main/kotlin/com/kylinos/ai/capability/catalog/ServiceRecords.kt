package com.kylinos.ai.capability.catalog

import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class Approval { AUTO, ALLOWED, DISABLED, REPLACED }

internal data class ServiceRecord(val owner: AppIdentity, val approval: Approval, val ids: Set<String>)

internal class ServiceRecords(private val file: File?, previouslySaved: Boolean, private val telemetry: Telemetry) {
    var recovery = false
        private set
    var initialized = false
        private set
    var migrationIds = emptySet<String>()
        private set
    var records: Map<String, ServiceRecord> = load(previouslySaved)
        private set

    private fun load(previouslySaved: Boolean): Map<String, ServiceRecord> {
        if (file == null) return emptyMap()
        try {
            if (Files.notExists(file.toPath()) && !previouslySaved) return emptyMap()
            val json = BoundedJson.parseObject(file.inputStream().use { it.readNBytes(MAX_BYTES + 1) }, MAX_BYTES)
            val body = json.getValue("record") as JsonObject
            require(json.string("sha256") == sha256(BoundedJson.canonical(body)))
            require(body["version"] == JsonPrimitive(1))
            val rows = body.getValue("apps") as JsonArray
            val seen = mutableSetOf<String>()
            val loaded = rows.map { item ->
                val row = item as JsonObject
                val name = requireNotNull(row.string("packageName")).also { require(it.isNotBlank()) }
                val certificate = requireNotNull(row.string("certificate")).also { require(SIGNERS.matches(it)) }
                val ids = (row.getValue("ids") as JsonArray).map {
                    require(it is JsonPrimitive && it.isString && EnvelopeCodec.isValidId(it.content) && seen.add(it.content))
                    it.content
                }.toSet()
                ServiceRecord(AppIdentity(name, certificate), Approval.valueOf(requireNotNull(row.string("approval"))), ids)
            }.associateBy { it.owner.packageName }
            require(loaded.size == rows.size && loaded.size <= MAX_APPS && seen.size <= MAX_IDS)
            recovery = (body.getValue("recovery") as JsonPrimitive).boolean
            migrationIds = (body["migration"] as? JsonArray).orEmpty().map {
                require(it is JsonPrimitive && it.isString && it.content in seen)
                it.content
            }.toSet()
            initialized = true
            return loaded
        } catch (_: Exception) {
            telemetry.event("service_records_damaged")
            recovery = true
            return emptyMap()
        }
    }

    fun save(next: Map<String, ServiceRecord>, migration: Set<String> = emptySet()): Boolean {
        if (initialized && next == records && migration == migrationIds) return true
        if (file != null) {
            val body = buildJsonObject {
                put("version", 1)
                put("recovery", recovery)
                if (migration.isNotEmpty()) put("migration", JsonArray(migration.map(::JsonPrimitive)))
                put("apps", JsonArray(next.values.map { record ->
                    buildJsonObject {
                        put("packageName", record.owner.packageName)
                        put("certificate", record.owner.certificate)
                        put("approval", record.approval.name)
                        put("ids", JsonArray(record.ids.map(::JsonPrimitive)))
                    }
                }))
            }
            val bytes = buildJsonObject {
                put("record", body)
                put("sha256", sha256(BoundedJson.canonical(body)))
            }.toUtf8()
            val temporary = File(file.path + ".tmp")
            try {
                if (bytes.size > MAX_BYTES) throw IOException("service records too large")
                temporary.outputStream().use {
                    it.write(bytes)
                    it.fd.sync()
                }
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: IOException) {
                telemetry.failure("service_store", error)
                return false
            }
            try {
                FileChannel.open(file.toPath().parent, StandardOpenOption.READ).use { it.force(true) }
            } catch (error: IOException) {
                telemetry.failure("service_directory", error)
            }
        }
        initialized = true
        migrationIds = migration
        records = next
        return true
    }

    companion object {
        const val MAX_APPS = 128
        const val MAX_IDS = 512
        private const val MAX_BYTES = 256 * 1024
        private val SIGNERS = Regex("[a-f0-9]{64}(,[a-f0-9]{64})*")
    }
}
