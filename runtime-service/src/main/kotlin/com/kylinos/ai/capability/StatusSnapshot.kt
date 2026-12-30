package com.kylinos.ai.capability

import com.kylinos.ai.capability.binding.BindingState
import com.kylinos.ai.capability.binding.ServiceBinding
import com.kylinos.ai.capability.call.Invocation
import com.kylinos.ai.capability.catalog.CatalogSnapshot
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.resource.HoldRegistry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun statusSnapshot(
    buildId: String,
    instanceId: String,
    uptimeMillis: Long,
    catalog: CatalogSnapshot,
    catalogReady: Boolean,
    bindings: Map<String, ServiceBinding>,
    calls: List<Invocation>,
    holds: HoldRegistry.Status,
    recovered: Boolean,
    guests: Map<String, Int>,
    events: List<Telemetry.DiagnosticEvent>,
    foreground: Boolean,
): JsonObject = buildJsonObject {
    put("schemaVersion", ContractNames.DIAGNOSTICS_SCHEMA)
    put("buildId", buildId.take(200))
    put("instanceId", instanceId)
    put("foreground", foreground)
    put("uptimeMillis", uptimeMillis)
    put("catalogRevision", catalog.revision)
    put("catalogReady", catalogReady)
    putRows("services", 45_000, catalog.entries.values.sortedBy { it.serviceId }.asSequence().map { entry ->
        val status = bindings[entry.serviceId]?.takeIf { it.entry == entry }?.status()
        buildJsonObject {
            put("serviceId", entry.serviceId)
            put("packageName", entry.identity.packageName)
            put("version", entry.declaration.serviceVersion.take(128))
            put("binding", (status?.state ?: BindingState.UNBOUND).wire)
            status?.failure?.let { put("reason", it.take(320)) }
            status?.health?.let { put("health", it) }
            status?.healthCheckedAt?.let { put("healthCheckedAt", it.toString()) }
            put("capabilities", buildJsonArray {
                entry.declaration.capabilities.forEach { capability ->
                    add(buildJsonObject {
                        put("id", capability.id)
                        put("version", capability.version.toString())
                        status?.missing?.get(capability.id to capability.version)?.let { put("reason", it.take(96)) }
                    })
                }
            })
        }
    })
    putRows("issues", 9_000, catalog.issues.asSequence().map { issue ->
        buildJsonObject {
            put("packageName", issue.packageName)
            issue.serviceId?.let { put("serviceId", it.take(128)) }
            issue.capabilityId?.let { put("capabilityId", it.take(128)) }
            put("code", issue.code.name)
            put("reason", issue.reason.take(320))
        }
    })
    val now = System.nanoTime()
    putRows("calls", 18_000, calls.sortedBy { it.startedNanos }.asSequence().mapNotNull { call ->
        val phase = call.phase
        if (phase == Invocation.Phase.SETTLED) return@mapNotNull null
        buildJsonObject {
            put("invocationId", call.id)
            put("serviceId", call.call.serviceId)
            put("capabilityId", call.call.capabilityId)
            put("callerId", call.connection.caller.callerId)
            put("phase", if (phase == Invocation.Phase.PENDING) "pending" else "dispatched")
            put("elapsedMillis", (now - call.startedNanos) / 1_000_000)
        }
    })
    put("systemUi", buildJsonObject {
        put("recovering", !recovered)
        putRows("awaitingReports", 3_000, holds.awaitingReports.sorted().asSequence().map { service ->
            buildJsonObject { put("serviceId", service) }
        })
        putRows("holds", 4_000, holds.holds.asSequence().filter { it.first.resourceId == ContractNames.RESOURCE_SYSTEM_UI }.map { (hold, confirmed) ->
            buildJsonObject {
                put("serviceId", hold.serviceId)
                put("callerId", hold.holder.callerId)
                put("state", hold.state.wire)
                put("confirmed", confirmed)
            }
        })
    })
    putRows("guests", 4_000, guests.toSortedMap().asSequence().map { (id, streams) ->
        buildJsonObject {
            put("id", id)
            put("streams", streams)
        }
    })
    putRows("events", 12_000, events.asSequence().map { event ->
        buildJsonObject {
            put("time", event.time.toString())
            put("kind", event.kind)
            put("fields", buildJsonObject { event.fields.forEach { (key, value) -> put(key, value) } })
        }
    })
}

private fun JsonObjectBuilder.putRows(key: String, budget: Int, rows: Sequence<JsonObject>) {
    var remaining = budget
    var omitted = 0
    put(key, buildJsonArray {
        for (row in rows) {
            val size = row.toString().length + 1
            if (size > remaining) omitted++ else {
                add(row)
                remaining -= size
            }
        }
    })
    if (omitted > 0) put("${key}Omitted", omitted)
}
