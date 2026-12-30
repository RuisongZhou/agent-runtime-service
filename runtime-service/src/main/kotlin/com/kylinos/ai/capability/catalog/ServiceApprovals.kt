package com.kylinos.ai.capability.catalog

import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Pairings
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val CatalogEntry.owner get() = AppIdentity(identity.packageName, identity.signerDigest)

internal class ServiceApprovals(
    private val scanner: PackageScanner,
    private val agents: Pairings?,
    telemetry: Telemetry,
) {
    private val store = ServiceRecords(agents?.serviceFile, agents?.hasOwnerRecord == true, telemetry)
    private var offered = emptyList<CatalogEntry>()
    private var error: String? = null
    private var routed = emptyMap<String, CatalogEntry>()
    var revision = UUID.randomUUID().toString()
        private set

    data class Decision(val action: String, val owner: AppIdentity, val uid: Int, val agentIds: Set<String>)

    private fun ServiceRecord.enabled(entry: CatalogEntry) = owner == entry.owner &&
        (approval == Approval.ALLOWED || approval == Approval.AUTO && entry.trust != ServiceTrust.USER)

    private fun Map<String, ServiceRecord>.owners() = values.flatMap { row -> row.ids.map { it to row.owner } }.toMap()

    fun reservations() = store.records.owners()

    fun check(decision: Decision): String? {
        if (agents?.hasOwnerRecord == false) return "failed"
        val (action, owner, uid, selected) = decision
        val record = store.records[owner.packageName]
        val current = offered.filter { it.owner == owner }
        if (action == "remove" && uid == -1) {
            return if (record?.owner == owner && current.isEmpty() && selected.isEmpty()) null else "gone"
        }
        if (current.isEmpty() || current.any { it.identity.uid != uid || !scanner.isCurrent(it.identity) }) return "gone"
        if (action != "allow" && selected.isNotEmpty()) return "invalid"
        if (selected.isNotEmpty()) {
            val owners = reservations()
            if (current.all { owners[it.serviceId]?.let { holder -> holder.packageName != owner.packageName } == true }) return "occupied"
        }
        val matching = record?.takeIf { it.owner == owner }
        val valid = when (action) {
            "allow" -> matching?.enabled(current.first()) != true && matching?.approval != Approval.DISABLED
            "disable" -> matching?.enabled(current.first()) == true
            "enable" -> matching?.approval == Approval.DISABLED
            "remove" -> matching != null
            else -> false
        }
        return if (valid) null else "gone"
    }

    fun update(valid: List<CatalogEntry>, issues: MutableList<CatalogIssue>, decision: Decision?): String {
        val (reserved, allowed) = valid.partition { it.trust == ServiceTrust.USER && '.' !in it.serviceId }
        for (entry in reserved) {
            issues += CatalogIssue(entry.identity.packageName, entry.identity.className, entry.serviceId, null,
                CatalogIssue.Code.RESERVED_SERVICE_ID, "Short serviceId requires a trusted signer; use a reverse-domain ID such as com.example.books")
        }
        val entries = allowed.sortedWith(compareBy({ it.trust }, { it.identity.packageName }, { it.identity.className }))
        val previous = store.records
        val next = previous.toMutableMap()
        val installed = entries.associateBy { it.identity.packageName }
        var problem: String? = null
        for ((name, record) in previous) {
            val signer = installed[name]?.identity?.signerDigest ?: scanner.signerOf(name)
            val replaced = signer != null && record.owner.certificate != signer
            val ids = if (record.ids.any { '.' !in it } && scanner.trustOf(record.owner.certificate) == ServiceTrust.USER) {
                record.ids.filterTo(mutableSetOf()) { '.' in it }
            } else record.ids
            next[name] = record.copy(approval = if (replaced) Approval.REPLACED else record.approval, ids = ids)
        }
        if (decision != null) {
            val name = decision.owner.packageName
            val old = next[name]?.takeIf { it.owner == decision.owner }
            when (decision.action) {
                "remove" -> next.remove(name)
                "disable" -> next[name] = requireNotNull(old).copy(approval = Approval.DISABLED)
                else -> {
                    if (name !in next && next.size >= ServiceRecords.MAX_APPS) return "full"
                    next[name] = ServiceRecord(decision.owner, Approval.ALLOWED, old?.ids.orEmpty())
                }
            }
        }
        val owners = next.owners().toMutableMap()
        val removed = decision?.takeIf { it.action == "remove" }?.owner
        val priority = if (removed == null) entries else entries.sortedBy { it.owner == removed }
        for (entry in priority) {
            val name = entry.identity.packageName
            if (name !in next && !store.recovery && entry.trust != ServiceTrust.USER) {
                if (next.size >= ServiceRecords.MAX_APPS) {
                    problem = "full"
                    continue
                }
                next[name] = ServiceRecord(entry.owner, Approval.AUTO, emptySet())
            }
            val record = next[name] ?: continue
            if (!record.enabled(entry) || entry.serviceId in owners) continue
            if (owners.size >= ServiceRecords.MAX_IDS) {
                if (decision?.owner == entry.owner) return "full"
                problem = "full"
                continue
            }
            owners[entry.serviceId] = entry.owner
            next[name] = record.copy(ids = record.ids + entry.serviceId)
        }
        if (next.size >= ServiceRecords.MAX_APPS || owners.size >= ServiceRecords.MAX_IDS) problem = "full"
        val eligible = owners.filterValues { next.getValue(it.packageName).approval != Approval.REPLACED }
        fun reconcile(map: Map<String, AppIdentity>) = agents == null || agents.reconcileOwners(map) == Pairings.Outcome.DONE
        val saved = when {
            agents != null && !agents.hasOwnerRecord -> migrate(entries, next, eligible, agents)
            removed != null && !reconcile(eligible.filterValues { it != removed }) -> false
            else -> reconcile(eligible) && store.save(next)
        }
        if (!saved) {
            problem = "failed"
            if (agents?.hasOwnerRecord == true) reconcile(store.records.filterValues { it.approval != Approval.REPLACED }.owners())
        }
        val accepted = sortedMapOf<String, CatalogEntry>()
        for (entry in entries) {
            val record = store.records[entry.identity.packageName]
            val code = when {
                record?.enabled(entry) != true || (!saved && routed[entry.serviceId] != entry) -> CatalogIssue.Code.UNTRUSTED
                entry.serviceId !in record.ids || entry.serviceId in accepted -> CatalogIssue.Code.DUPLICATE_SERVICE_ID
                else -> {
                    accepted[entry.serviceId] = entry
                    continue
                }
            }
            val reason = if (code == CatalogIssue.Code.UNTRUSTED) "not enabled" else "the Service ID is occupied"
            issues += CatalogIssue(entry.identity.packageName, entry.identity.className, entry.serviceId, null, code, reason)
        }
        if (offered != entries || routed != accepted || previous != store.records || problem != error || decision != null) {
            revision = UUID.randomUUID().toString()
        }
        offered = entries
        routed = accepted
        error = problem
        return if (saved) "done" else "failed"
    }

    private fun migrate(
        entries: List<CatalogEntry>,
        next: Map<String, ServiceRecord>,
        eligible: Map<String, AppIdentity>,
        policy: Pairings,
    ): Boolean {
        if (!store.initialized) {
            val legacy = entries.filter { it.trust == ServiceTrust.SAME_SIGNER }.groupBy { it.serviceId }
                .filter { (id, group) -> group.size == 1 && group.single().owner == eligible[id] }.keys
            if (!store.save(next, legacy)) return false
        }
        val frozen = reservations().filterKeys { it in store.migrationIds }
        if (policy.reconcileOwners(eligible, frozen) != Pairings.Outcome.DONE) return false
        return store.save(next) || next == store.records
    }

    fun entries() = routed

    fun describe(json: JsonObjectBuilder) = with(json) {
        put("serviceRevision", revision)
        (error ?: "corrupt".takeIf { store.recovery })?.let { put("serviceError", it) }
        val groups = offered.groupBy { it.owner }
        val owners = store.records.owners()
        val apps = groups.keys + store.records.values.map { it.owner }
        put("serviceApps", JsonArray(apps.map { owner ->
            val services = groups[owner].orEmpty()
            val entry = services.firstOrNull()
            val record = store.records[owner.packageName]?.takeIf { it.owner == owner }
            buildJsonObject {
                put("packageName", owner.packageName)
                put("certificate", owner.certificate)
                put("uid", entry?.identity?.uid ?: -1)
                put("name", entry?.declaration?.name?.take(96) ?: owner.packageName)
                if (record?.approval == Approval.REPLACED) put("replaced", true)
                put("automatic", entry != null && entry.trust != ServiceTrust.USER && !store.recovery)
                put("state", when {
                    entry == null -> "missing"
                    record?.approval == Approval.DISABLED -> "disabled"
                    record?.enabled(entry) == true -> "enabled"
                    else -> "pending"
                })
                put("services", JsonArray(services.map { candidate ->
                    buildJsonObject {
                        put("id", candidate.serviceId)
                        put("name", candidate.declaration.name.take(96))
                        candidate.declaration.description?.let { put("description", it.take(320)) }
                        put("capabilities", JsonArray(candidate.declaration.capabilities.map { JsonPrimitive(it.name.take(96)) }))
                        val holder = owners[candidate.serviceId]
                        put("occupied", holder != null && holder.packageName != owner.packageName ||
                            routed[candidate.serviceId]?.let { it.owner == owner && it != candidate } == true)
                    }
                }))
            }
        }))
    }
}
