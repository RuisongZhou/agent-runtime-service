package dev.moss.runtime.catalog

import dev.moss.runtime.contract.DescriptorCheck
import dev.moss.runtime.contract.Operation
import dev.moss.runtime.observe.Telemetry
import dev.moss.runtime.policy.Pairings
import dev.moss.runtime.policy.Permit
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/**
 * Holds the current snapshot and rebuilds it from the package scanner.
 *
 * All refreshes run on [executor], a single thread. A package is suspended as soon as a change is
 * reported, so calls that arrive in between wait for the refresh through [afterRefresh].
 */
class Catalog(
    private val scanner: PackageScanner,
    private val executor: Executor,
    private val telemetry: Telemetry,
    instanceId: String,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** [changed] and [removed] are entries of the previous snapshot that must no longer be used. */
    class Change(
        val snapshot: CatalogSnapshot,
        val removed: List<CatalogEntry>,
        val changed: List<CatalogEntry>,
        val added: List<CatalogEntry>,
        val stopped: Set<String>,
    )

    internal var approvals = ServiceApprovals(scanner, null, telemetry)
        private set

    internal fun loadApprovals(agents: Pairings) {
        approvals = ServiceApprovals(scanner, agents, telemetry)
    }

    internal fun <T> manage(action: Catalog.() -> T): T = FutureTask { action() }.also(executor::execute).get()

    internal fun decide(revision: String, decision: ServiceApprovals.Decision, agents: Pairings): String {
        if (revision != approvals.revision) return "gone"
        val name = decision.owner.packageName
        if (isSuspended(name) || scanner.scanPackage(name).toSet() != candidates[name].orEmpty().toSet()) {
            refreshPackage(name)
            return "gone"
        }
        approvals.check(decision)?.let {
            if (it == "gone") refreshPackage(name)
            return it
        }
        val result = publish(decision)
        if (result != "done" || decision.agentIds.isEmpty()) return result
        val ids = snapshot.entries.filterValues { it.owner == decision.owner }.keys
        return if (agents.addServices(decision.agentIds, ids) == Pairings.Outcome.DONE) "done" else "partial"
    }

    fun permit(policy: Permit): Permit {
        val then = snapshot
        return Permit { operation, entry, capability ->
            val now = snapshot
            now.entries[entry.serviceId] == entry &&
                (operation == Operation.DISCOVER ||
                    (then.entries[entry.serviceId]?.owner?.let { it == entry.owner } != false &&
                        then.activations[entry.serviceId] == now.activations[entry.serviceId])) &&
                policy.allows(operation, entry, capability)
        }
    }

    private val revisionPrefix = instanceId.take(8)
    private var revisionNumber = 0L

    /** Only touched on [executor]. */
    private val candidates = LinkedHashMap<String, List<Candidate>>()

    private val lock = Any()

    /** Refreshes reported but not yet published, per package. */
    private val suspended = HashMap<String, Int>()
    private val queued = HashSet<String>()
    private var fullRefreshQueued = false

    @Volatile
    var trustRefreshPending = false
        private set

    /** Entries whose running Service contradicted the static declaration, until the package changes or a full rescan. */
    private val conflicts = HashMap<ComponentIdentity, String>()

    @Volatile
    var snapshot = CatalogSnapshot("$revisionPrefix-0", emptyMap(), emptyList())
        private set

    @Volatile
    private var refreshedAt: Long? = null

    /** Invoked on [executor] after a new snapshot was published. */
    var onChange: (Change) -> Unit = {}

    fun isSuspended(packageName: String): Boolean = synchronized(lock) { trustRefreshPending || packageName in suspended }

    fun ageMillis(): Long = refreshedAt?.let { (nanoTime() - it) / 1_000_000 } ?: Long.MAX_VALUE

    /** Runs [action] once every refresh requested so far has been published. */
    fun afterRefresh(action: () -> Unit) = executor.execute(action)

    fun refreshPackage(packageName: String) {
        synchronized(lock) {
            if (!queued.add(packageName)) return
            suspended.merge(packageName, 1, Int::plus)
        }
        executor.execute {
            // A change reported during the scan must queue another one.
            synchronized(lock) { queued.remove(packageName) }
            try {
                if (refreshedAt == null) {
                    refreshAll()
                    return@execute
                }
                timed("catalog_refresh_package") {
                    val found = scanner.scanPackage(packageName)
                    candidates[packageName] = found
                    // A late report about an unchanged package says nothing new about its contract.
                    val installed = found.filterIsInstance<Candidate.Valid>().map { it.entry.identity }
                    clearConflicts { it.packageName == packageName && it !in installed }
                    publish()
                }
            } finally {
                synchronized(lock) { suspended.compute(packageName) { _, n -> if (n == null || n <= 1) null else n - 1 } }
            }
        }
    }

    fun refreshAll(trustChanged: Boolean = false) {
        synchronized(lock) {
            if (trustChanged) trustRefreshPending = true
            if (fullRefreshQueued) return
            fullRefreshQueued = true
        }
        executor.execute {
            synchronized(lock) { fullRefreshQueued = false }
            try {
                timed("catalog_refresh_all") {
                    val found = try {
                        scanner.scanAll()
                    } catch (error: RuntimeException) {
                        if (!trustRefreshPending || refreshedAt == null) throw error
                        telemetry.failure("trust_rescan", error)
                        snapshot.entries.values.filter { entry ->
                            entry.trust != ServiceTrust.CONFIGURED && runCatching { scanner.isCurrent(entry.identity) }.getOrDefault(false)
                        }.map { Candidate.Valid(it) }
                    }
                    candidates.clear()
                    found.groupByTo(LinkedHashMap()) { it.packageName }.let(candidates::putAll)
                    clearConflicts { true }
                    publish()
                    refreshedAt = nanoTime()
                }
            } finally {
                synchronized(lock) { if (!fullRefreshQueued) trustRefreshPending = false }
            }
        }
    }

    /** Stops routing to an entry whose describe() did not match. Evaluated again after a full rescan. */
    fun reportConflict(entry: CatalogEntry, conflict: DescriptorCheck.Conflict) {
        synchronized(lock) { conflicts[entry.identity] = conflict.reason }
        executor.execute { publish() }
    }

    private fun clearConflicts(predicate: (ComponentIdentity) -> Boolean) {
        synchronized(lock) { conflicts.keys.removeAll(predicate) }
    }

    private fun publish(decision: ServiceApprovals.Decision? = null): String {
        val conflictReasons = synchronized(lock) { conflicts.toMap() }
        val issues = mutableListOf<CatalogIssue>()
        val valid = mutableListOf<CatalogEntry>()
        for (candidate in candidates.values.flatten()) {
            when (candidate) {
                is Candidate.Rejected -> issues += candidate.issue
                is Candidate.Valid -> {
                    val reason = conflictReasons[candidate.entry.identity]
                    if (reason == null) valid += candidate.entry
                    else issues += candidate.entry.issue(CatalogIssue.Code.CONTRACT_CONFLICT, reason)
                }
            }
        }
        val result = approvals.update(valid, issues, decision)
        if (result == "full") return result
        val entries = approvals.entries()
        for (entry in entries.values) {
            entry.declaration.isolated.mapTo(issues) {
                entry.issue(CatalogIssue.Code.UNKNOWN_RESOURCE, it.reason).copy(capabilityId = it.id)
            }
        }

        val previous = snapshot
        val removed = previous.entries.values.filter { it.serviceId !in entries }
        val changed = previous.entries.values.filter { old ->
            entries[old.serviceId] != null && (entries[old.serviceId] != old ||
                decision?.action == "remove" && decision.owner == old.owner && result == "done")
        }
        val added = entries.values.filter { it.serviceId !in previous.entries }
        if (removed.isEmpty() && changed.isEmpty() && added.isEmpty()) {
            if (issues != previous.issues) snapshot = CatalogSnapshot(previous.revision, entries, issues, previous.activations)
            return result
        }
        val stopped = (removed + changed).filter { old ->
            decision?.owner == old.owner || entries[old.serviceId]?.let { it.owner != old.owner } == true
        }.map { it.serviceId }.toSet()
        val owners = approvals.reservations()
        val activations = previous.activations.filterKeys { it in owners }.toMutableMap()
        for ((id, owner) in owners) {
            if (owner == decision?.owner || id in stopped) activations[id] = revisionNumber + 1
        }
        val next = CatalogSnapshot("$revisionPrefix-${++revisionNumber}", entries, issues, activations)
        snapshot = next
        telemetry.event(
            "catalog_changed", "revision" to next.revision, "services" to entries.size,
            "added" to added.size, "changed" to changed.size, "removed" to removed.size, "issues" to issues.size,
        )
        onChange(Change(next, removed, changed, added, stopped))
        return result
    }

    private fun CatalogEntry.issue(code: CatalogIssue.Code, reason: String) =
        CatalogIssue(identity.packageName, identity.className, serviceId, null, code, reason)

    private inline fun timed(name: String, action: () -> Unit) {
        val start = nanoTime()
        action()
        telemetry.time(name, nanoTime() - start)
    }
}
