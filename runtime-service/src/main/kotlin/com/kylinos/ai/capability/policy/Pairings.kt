package com.kylinos.ai.capability.policy

import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.observe.Telemetry
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.text.Normalizer
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Stands for a virtual machine where an agent has the UID of its app. No app has it. */
internal const val GUEST_UID = -1

/**
 * Access of other apps and of agents that run in them, which have neither the signature nor a permission.
 *
 * An agent presents a secret it made up itself. An unknown secret only leads to a request with a random
 * code. The user compares the code on both sides, selects Services and decides. The grant belongs to
 * the secret and to the UID that presented it, so a copied secret is useless in another app. The name
 * is what the agent calls itself and decides nothing.
 *
 * A virtual machine is one agent, with [GUEST_UID] in place of the UID. After its first request it does not send
 * the secret again. Both sides prove that they know the digest instead, see [Proof].
 *
 * An app that connects over Binder needs no secret and no code, because the system vouches for its package
 * and certificate. Its request leads to the same grant that the user can also give to a trusted app.
 *
 * Secrets are kept as digests. Neither they nor the codes are logged.
 */
internal class Pairings(
    private val file: File,
    private val telemetry: Telemetry,
    /** Monotonic milliseconds. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val saveRetryMillis: Long = 30_000,
    private val resolve: (Int) -> AppIdentity? = { null },
    private val installedUid: (String) -> Int? = { null },
    private val label: (String, Int) -> String? = { _, _ -> null },
    internal val serviceFile: File? = null,
) : CallerPolicy {
    private data class Selection(val addition: Long, val owner: AppIdentity) {
        fun matches(entry: CatalogEntry) =
            owner.packageName == entry.identity.packageName && owner.certificate == entry.identity.signerDigest
    }

    /** Each Service has a number that is new whenever the user adds it, also when it was there before. */
    private data class Agent(
        val id: String,
        val name: String,
        val uid: Int,
        val digest: String?,
        val services: Map<String, Selection>,
        val owner: AppIdentity? = null,
    ) {
        val trusted get() = digest == null
        val key = if (digest == null) "app:" + requireNotNull(owner).packageName else pairingKey(digest, owner)

        /** Key of a pending request. */
        val requestKey get() = digest ?: key

        /** Key in the closed decisions. An app with another certificate is another app. */
        val decisionKey get() = if (digest == null) appKey(requireNotNull(owner)) else key

        fun matches(current: AppIdentity?) = owner == null || owner == current

        fun pairedWith(app: AppIdentity, currentUid: Int?) = !trusted && if (owner == null) uid == currentUid else owner == app
    }

    private class Request(val agent: Agent, val code: String, val expires: Long)

    /** Wire values of `pairResult`. */
    enum class Status { ALLOWED, PENDING, DENIED, EXPIRED, REVOKED, INVALID, BUSY, UNKNOWN }

    class Reply(val status: Status, val code: String? = null, val caller: Caller? = null)

    /** Answers to the app in which the user decides. */
    enum class Outcome {
        DONE,

        /** The request or agent does not exist any more, or the code belongs to another request. */
        GONE,

        /** Nothing or an unknown Service was selected. */
        INVALID,

        FULL,

        /** The decision could not be stored. Only a revocation takes effect anyway, and storing it is tried again. */
        FAILED,
    }

    private val random = SecureRandom()
    private val permits = TrustPermits(file)

    /** By [Agent.requestKey]. */
    private val requests = LinkedHashMap<String, Request>()

    /** How earlier requests and grants ended. Expired ones are forgotten with the process. */
    private val closed = LinkedHashMap<String, Status>()

    private var revoked: Map<String, Agent> = emptyMap()

    /** When a UID made its latest new requests. */
    private val attempts = HashMap<Int, ArrayDeque<Long>>()
    private val streams = HashMap<String, MutableSet<Closeable>>()

    /** Names for events about agents that are gone. */
    private val names = LinkedHashMap<String, String>()

    /** A revocation is in effect, but a restart would undo it. */
    private var unsaved = false
    private var retrying = false

    /** Taken before the lock of this object, and held until the open connections follow a decision. */
    private val decisions = Any()

    /** By agent ID. Replaced as a whole, so the policy reads it without a lock. */
    @Volatile
    private var grants: Map<String, Agent> = emptyMap()

    /** Not stored, because no request outlives the process. */
    private var additions = 0L
    private var serviceOwners = emptyMap<String, AppIdentity>()
    var hasStoredRecord = !Files.notExists(file.toPath())
        private set
    private var damaged = false

    /**
     * Told after the grant of an agent changed, so that open connections follow. [withdrawn] are the
     * Services it lost. The next decision waits for the return: what is allowed again must not find
     * anything left from before.
     */
    @Volatile
    var onChange: (callerId: String, withdrawn: Set<String>) -> Unit = { _, _ -> }

    init {
        load()
    }

    override fun allows(caller: Caller, operation: Operation, entry: CatalogEntry, capability: CapabilityDeclaration?): Boolean =
        !caller.needsGrant || grants[caller.callerId]?.services?.get(entry.serviceId)?.matches(entry) == true

    override fun permit(caller: Caller): Permit {
        if (!caller.needsGrant) return super.permit(caller)
        val then = grants[caller.callerId]?.services.orEmpty()
        return Permit { _, entry, _ ->
            val addition = then[entry.serviceId]
            addition != null && addition.matches(entry) && addition == grants[caller.callerId]?.services?.get(entry.serviceId)
        }
    }

    override fun admits(caller: Caller): Boolean = !caller.needsGrant || caller.callerId in grants

    private fun newId() = "${ContractNames.AGENT_CALLER_PREFIX}${UUID.randomUUID()}"

    /** [renew] asks again after a request or a grant ended. Without it the agent only learns how it ended. */
    fun present(uid: Int, secret: String, name: String, renew: Boolean, checkOnly: Boolean = false, stream: Closeable): Reply =
        if (SECRET.matches(secret)) presentDigest(uid, sha256(secret), name, renew, checkOnly, stream) else Reply(Status.INVALID)

    /** The digest that [keyId] names, or null when nothing is known about it. Says nothing about whether it is allowed. */
    @Synchronized
    fun digestOf(keyId: String): String? {
        expire()
        val known = (grants.values + revoked.values).mapNotNull { it.digest } + requests.keys + closed.keys
        return known.find { SECRET.matches(it) && Proof.keyId(it) == keyId }
    }

    /** Like [present], for a peer that has proved that it knows the secret behind [digest]. */
    @Synchronized
    fun presentDigest(uid: Int, digest: String, name: String, renew: Boolean, checkOnly: Boolean = false, stream: Closeable): Reply {
        expire()
        val owner = resolve(uid)
        if (owner != null) {
            val trusted = trustedApp(owner)
            if (trusted != null) return if (trusted.id in grants) connect(trusted, stream, uid, owner) else Reply(Status.REVOKED)
        }
        val pairing = Pairing(digest, owner)
        val grant = pairing.active
        val prior = pairing.prior
        val request = requests[digest]
        if ((grant ?: prior.firstOrNull() ?: request?.agent)?.let { it.uid != uid } == true) return Reply(Status.INVALID)
        if (grant != null && grant.matches(owner) && !pairing.blocked) {
            if (owner == null && conflictsWithTrust(grant, null)) return Reply(Status.REVOKED)
            return connect(grant, stream, uid, owner)
        }
        if (request != null) {
            if (owner == null || request.agent.matches(owner)) return Reply(Status.PENDING, request.code)
            requests.remove(digest)
        }
        if (!renew || checkOnly) {
            pairing.lastDecision()?.let { return Reply(it) }
            if (checkOnly || grant != null || prior.isNotEmpty()) return Reply(Status.REVOKED)
        }
        if (!mayAsk(uid)) return Reply(Status.BUSY)
        val agent = Agent(newId(), readableName(name), uid, digest, emptyMap(), owner)
        val code = generateSequence { random.nextInt(1_000_000).toString().padStart(6, '0') }
            .first { code -> requests.values.none { it.code == code } }
        closed.remove(pairing.key)
        requests[digest] = Request(agent, code, now() + REQUEST_MILLIS)
        report("agent_requested", agent)
        return Reply(Status.PENDING, code)
    }

    /**
     * For an app that connects over Binder. [uid] must be the one Binder reports. Like an agent, the app asks
     * by itself only once. After a refusal the user has to want it, which is what [renew] stands for.
     */
    @Synchronized
    fun presentApp(uid: Int, renew: Boolean, stream: Closeable): Reply {
        expire()
        val owner = resolve(uid) ?: return Reply(Status.INVALID)
        trustedApp(owner)?.let {
            return if (it.id in grants) connect(it, stream, uid, owner, Caller.Kind.APP) else Reply(Status.REVOKED)
        }
        val agent = Agent(newId(), label(owner.packageName, uid) ?: owner.packageName, uid, null, emptyMap(), owner)
        val request = requests[agent.requestKey]
        if (request != null) {
            if (request.agent.owner == owner && request.agent.uid == uid) return Reply(Status.PENDING)
            requests.remove(agent.requestKey)
        }
        if (!renew) closed[agent.decisionKey]?.let { return Reply(it) }
        if (!mayAsk(uid)) return Reply(Status.BUSY)
        closed.remove(agent.decisionKey)
        requests[agent.requestKey] = Request(agent, "", now() + REQUEST_MILLIS)
        report("agent_requested", agent)
        return Reply(Status.PENDING)
    }

    private inner class Pairing(val digest: String, val owner: AppIdentity?) {
        val active = grants.values.find { it.digest == digest }
        val prior = revoked.values.filter { it.digest == digest }
        val blocked = prior.any { it.matches(owner) }
        val canApprove = owner != null || (active?.owner == null && prior.none { it.owner != null })
        val key = pairingKey(digest, owner)

        fun lastDecision(): Status? {
            if (blocked) return Status.REVOKED
            if (owner == null) return closed.entries.lastOrNull { it.key.substringBefore(':') == digest }?.value
            return closed[key] ?: closed[digest]
        }
    }

    private fun trustedApp(owner: AppIdentity) = (grants.values.asSequence() + revoked.values.asSequence())
        .find { it.trusted && it.owner == owner }

    private fun conflictsWithTrust(agent: Agent, current: AppIdentity?): Boolean {
        if (current != null) return trustedApp(current) != null
        return (grants.values.asSequence() + revoked.values.asSequence()).any {
            it.trusted && (installedUid(it.owner!!.packageName) ?: it.uid) == agent.uid
        }
    }

    private fun relatedTo(agent: Agent): (Agent) -> Boolean {
        val app = agent.owner!!
        val uid = installedUid(app.packageName) ?: agent.uid
        val current = resolve(uid)
        val candidate = uid.takeIf { current == null || current == app }
        return { it.pairedWith(app, candidate) }
    }

    private fun connect(grant: Agent, stream: Closeable, uid: Int, owner: AppIdentity?, kind: Caller.Kind = Caller.Kind.AGENT): Reply {
        // A machine has one Bridge. When that connects again it has given up the stream before, even if it still looks alive here.
        if (grant.uid == GUEST_UID) streams.remove(grant.id)?.forEach(Closeable::close)
        val own = streams[grant.id].orEmpty()
        if (own.size >= MAX_STREAMS_PER_AGENT || streams.values.sumOf { it.size } >= MAX_STREAMS) return Reply(Status.BUSY)
        streams.getOrPut(grant.id, ::mutableSetOf).add(stream)
        val name = if (grant.trusted) owner?.let { label(it.packageName, uid) } else grant.name.ifBlank { null }
        val caller = Caller(
            grant.id, kind, diagnostics = false, name = name,
            packageName = owner?.packageName, nameSelfReported = !grant.trusted && name != null,
        )
        return Reply(Status.ALLOWED, caller = caller)
    }

    /** New requests are what the user sees, so one app cannot fill the list or keep asking. */
    private fun mayAsk(uid: Int): Boolean {
        val oldest = now() - ATTEMPT_WINDOW_MILLIS
        attempts.values.forEach { times -> times.removeAll { it <= oldest } }
        attempts.values.removeAll { it.isEmpty() }
        if (requests.size >= MAX_REQUESTS || requests.values.count { it.agent.uid == uid } >= MAX_REQUESTS_PER_UID) return false
        val own = attempts.getOrPut(uid, ::ArrayDeque)
        if (own.size >= MAX_ATTEMPTS) return false
        own.addLast(now())
        return true
    }

    @Synchronized
    fun release(caller: Caller, stream: Closeable) {
        val own = streams[caller.callerId] ?: return
        own.remove(stream)
        if (own.isEmpty()) streams.remove(caller.callerId)
    }

    fun trust(app: AppIdentity, uid: Int, services: Set<String>, available: Set<String>): Outcome = decide(null) {
        if (services.isEmpty() || !available.containsAll(services) || !serviceOwners.keys.containsAll(services)) return@decide Outcome.INVALID
        if (resolve(uid) != app) return@decide Outcome.GONE
        val trusted = (grants.values + revoked.values).filter { it.trusted }
        if (trusted.any { it.owner?.packageName == app.packageName }) return@decide Outcome.GONE
        if (trusted.size >= MAX_TRUSTED) return@decide Outcome.FULL
        fun paired(agent: Agent) = agent.pairedWith(app, uid)
        val active = grants.filterValues { !paired(it) }
        val retained = revoked.filterValues { !paired(it) }
        val agent = Agent(newId(), app.packageName, uid, null, emptyMap(), app).with(services)
        val blocked = retained.size < revoked.size
        val saved = if (blocked) save(active, retained + (agent.key to agent)) else save(active + (agent.id to agent), retained)
        if (!saved) return@decide Outcome.FAILED
        requests.values.removeAll { paired(it.agent) || it.agent.requestKey == agent.requestKey }
        report(if (blocked) "agent_revoked" else "agent_allowed", agent)
        Outcome.DONE
    }

    fun removeTrust(id: String): Outcome = decide(id) {
        val agent = (grants[id] ?: revoked.values.find { it.id == id })?.takeIf { it.trusted } ?: return@decide Outcome.GONE
        val paired = relatedTo(agent)
        val active = grants.filterValues { it.id != id && !paired(it) }
        val retained = revoked.filterValues { it.id != id && !paired(it) }
        // The app notices the end of its connection and would ask again at once.
        val previous = closed.put(agent.decisionKey, Status.REVOKED)
        if (!save(active, retained)) {
            if (previous == null) closed.remove(agent.decisionKey) else closed[agent.decisionKey] = previous
            return@decide Outcome.FAILED
        }
        trimClosed()
        requests.values.removeAll { paired(it.agent) }
        report("agent_removed", agent)
        Outcome.DONE
    }

    fun allow(id: String, code: String, services: Set<String>, available: Set<String>): Outcome = decide(id) {
        // A request of an app is granted with trust(), which checks its identity.
        val agent = requestOf(id, code)?.agent?.takeIf { !it.trusted } ?: return@decide Outcome.GONE
        if (services.isEmpty() || !available.containsAll(services) || !serviceOwners.keys.containsAll(services)) return@decide Outcome.INVALID
        grant(agent.with(services), "agent_allowed")
    }

    private fun grant(previous: Agent, event: String): Outcome {
        val agent = if (previous.trusted) previous else {
            val current = resolve(previous.uid)
            if (!previous.matches(current) || conflictsWithTrust(previous, current)) return Outcome.GONE
            if (!Pairing(requireNotNull(previous.digest), current).canApprove) return Outcome.GONE
            previous.copy(owner = current)
        }
        val retained = if (agent.trusted) grants else grants.filterValues { it.digest != agent.digest }
        if (!agent.trusted && retained.values.count { !it.trusted } >= MAX_AGENTS) return Outcome.FULL
        val history = if (agent.trusted) revoked - agent.key else revoked - agent.key - requireNotNull(agent.digest)
        if (!save(retained + (agent.id to agent), history)) return Outcome.FAILED
        agent.digest?.let(requests::remove)
        report(event, agent)
        return Outcome.DONE
    }

    fun deny(id: String, code: String): Outcome = decide(id) {
        val agent = requestOf(id, code)?.agent ?: return@decide Outcome.GONE
        requests.remove(agent.requestKey)
        close(agent, Status.DENIED)
        // Without the record, the agent may ask once more after a restart. It gains nothing else.
        save(grants)
        report("agent_denied", agent)
        Outcome.DONE
    }

    /** A Service the agent already has may stay selected while it is not installed. */
    fun change(id: String, services: Set<String>, available: Set<String>): Outcome = decide(id) {
        val agent = grants[id] ?: return@decide Outcome.GONE
        if (services.isEmpty() || !(available + agent.services.keys).containsAll(services) ||
            !serviceOwners.keys.containsAll(services)) return@decide Outcome.INVALID
        if (!save(grants + (id to agent.with(services)))) return@decide Outcome.FAILED
        report("agent_changed", agent)
        Outcome.DONE
    }

    fun revoke(id: String): Outcome = decide(id) {
        val agent = grants[id] ?: return@decide Outcome.GONE
        if (agent.trusted) {
            val paired = relatedTo(agent)
            grants = grants.filterValues { it.id != id && !paired(it) }
            revoked = revoked.filterValues { !paired(it) }
            requests.values.removeAll { paired(it.agent) }
        } else grants = grants - id
        revoked = revoked + (agent.key to agent)
        if (revoked.values.count { !it.trusted } > MAX_REVOKED) {
            val oldest = revoked.values.first { !it.trusted }
            revoked = revoked - oldest.key
            close(oldest, Status.REVOKED)
        }
        if (agent.trusted) {
            permits.withdraw(agent.id)
            syncDirectory()
        }
        val saved = save(grants)
        report("agent_revoked", agent)
        if (saved) return@decide Outcome.DONE
        saveLater()
        Outcome.FAILED
    }

    fun restore(id: String): Outcome = decide(id) {
        val previous = revoked.values.find { it.id == id } ?: return@decide Outcome.GONE
        val agent = previous.copy(id = newId(), services = emptyMap())
        grant(agent.with(previous.services.keys), "agent_restored")
    }

    fun forgetRevoked(id: String): Outcome = decide(id) {
        val previous = revoked.values.find { it.id == id } ?: return@decide Outcome.GONE
        if (previous.trusted) return@decide Outcome.GONE
        if (save(grants, revoked - previous.key)) Outcome.DONE else Outcome.FAILED
    }

    /** A revocation must not be undone by a restart, so it does not wait for the next decision. */
    private fun saveLater() {
        unsaved = true
        if (retrying) return
        retrying = true
        Thread({
            // Another decision may have stored it in the meantime.
            do Thread.sleep(saveRetryMillis) while (synchronized(this) { (unsaved && !save(grants)).also { retrying = it } })
        }, "agent-store").apply { isDaemon = true }.start()
    }

    private inline fun decide(id: String?, action: () -> Outcome): Outcome = synchronized(decisions) {
        if (damaged) return Outcome.FAILED
        val before = grants
        val outcome = synchronized(this) {
            expire()
            action()
        }
        // Without the inner lock, because connections take their own.
        if (grants !== before) {
            val changed = before.keys.filter { before[it] != grants[it] }.toSet() + setOfNotNull(id)
            changed.forEach { caller -> onChange(caller, before[caller]?.services?.keys.orEmpty() - grants[caller]?.services?.keys.orEmpty()) }
        }
        outcome
    }

    private fun requestOf(id: String, code: String) = requests.values.find { it.agent.id == id && it.code == code }

    private fun Agent.with(selected: Set<String>) = copy(services = selected.associateWith {
        services[it] ?: Selection(++additions, serviceOwners.getValue(it))
    })

    fun reconcileOwners(owners: Map<String, AppIdentity>): Outcome = decide(null) {
        val initialize = serviceFile != null && !hasStoredRecord
        if (!initialize && serviceOwners == owners) return@decide Outcome.DONE
        fun reconcile(agent: Agent) = agent.copy(services = agent.services.filter { (id, selection) ->
            selection.owner == owners[id]
        })
        val next = grants.mapValues { reconcile(it.value) }
        val retained = revoked.mapValues { reconcile(it.value) }
        val previous = serviceOwners
        serviceOwners = owners
        if ((initialize || next != grants || retained != revoked) && !save(next, retained)) {
            serviceOwners = previous
            return@decide Outcome.FAILED
        }
        Outcome.DONE
    }

    fun addServices(ids: Set<String>, services: Set<String>): Outcome = decide(null) {
        if (!grants.keys.containsAll(ids) || services.isEmpty() || !serviceOwners.keys.containsAll(services)) return@decide Outcome.GONE
        val next = grants.mapValues { (id, agent) -> if (id in ids) agent.with(agent.services.keys + services) else agent }
        if (save(next)) Outcome.DONE else Outcome.FAILED
    }

    private fun expire() {
        val time = now()
        requests.values.filter { it.expires <= time }.forEach {
            requests.remove(it.agent.requestKey)
            close(it.agent, Status.EXPIRED)
        }
    }

    private fun close(agent: Agent, status: Status) {
        if (agent.key in revoked) return
        closed.remove(agent.decisionKey)
        closed[agent.decisionKey] = status
        trimClosed()
    }

    private fun trimClosed() {
        // Requests expire without the user, so they must not displace what the user decided.
        if (closed.size > MAX_CLOSED) closed.remove((closed.entries.find { it.value == Status.EXPIRED } ?: closed.entries.first()).key)
    }

    private fun report(kind: String, agent: Agent) {
        names.remove(agent.id)
        names[agent.id] = agent.name
        if (names.size > MAX_NAMES) names.remove(names.keys.first())
        telemetry.event(kind, "caller" to agent.id, "uid" to agent.uid)
    }

    /** For the app in which the user decides, and for nobody else: it contains the codes. */
    @Synchronized
    fun snapshot(): JsonObject {
        expire()
        fun describe(agent: Agent, more: JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("id", agent.id)
            put("name", agent.name)
            put("uid", agent.uid)
            agent.owner?.let {
                put("trusted", agent.trusted)
                put(if (agent.trusted) "packageName" else "pairedPackageName", it.packageName)
                put("certificate", it.certificate)
            }
            more()
        }
        return buildJsonObject {
            put("requests", JsonArray(requests.values.filter { !it.agent.trusted }.map { describe(it.agent) { put("code", it.code) } }))
            // Apart from the others, because there is no code to compare.
            put("appRequests", JsonArray(requests.values.filter { it.agent.trusted }.map { describe(it.agent) {} }))
            put("agents", JsonArray(grants.values.map {
                describe(it) {
                    put("streams", streams[it.id].orEmpty().size)
                    put("services", JsonArray(it.services.keys.sorted().map(::JsonPrimitive)))
                }
            }))
            put("revoked", JsonArray(revoked.values.map {
                describe(it) { put("services", JsonArray(it.services.keys.sorted().map(::JsonPrimitive))) }
            }))
            put("unsaved", unsaved)
            put("names", JsonObject((names + revoked.values.associate { it.id to it.name } + grants.mapValues { it.value.name }).mapValues { JsonPrimitive(it.value) }))
        }
    }

    /** Synced, because a revocation has to survive a power loss. */
    private fun save(next: Map<String, Agent>, retained: Map<String, Agent> = revoked): Boolean {
        var pairedBytes = 0
        var trustedBytes = 0
        fun encode(agents: Collection<Agent>) = buildJsonArray {
            agents.forEach { agent ->
                val fields = buildJsonObject {
                    put("id", agent.id)
                    put("name", agent.name)
                    put("uid", agent.uid)
                    agent.digest?.let { put("digest", it) }
                    put("services", JsonArray(agent.services.keys.map(::JsonPrimitive)))
                }
                if (!agent.trusted) pairedBytes += fields.toUtf8().size
                val row = if (agent.owner == null) fields else buildJsonObject {
                    fields.forEach { (key, value) -> put(key, value) }
                    put("packageName", agent.owner.packageName)
                    put("certificate", agent.owner.certificate)
                    if (agent.trusted) put("trusted", true)
                }
                if (agent.trusted) trustedBytes += row.toUtf8().size
                add(row)
            }
        }
        val active = encode(next.values)
        val inactive = encode(retained.values)
        if (pairedBytes > MAX_AGENT_BYTES || trustedBytes > MAX_TRUSTED_BYTES) return false
        val record = buildJsonObject {
            put("version", RECORD_VERSION)
            val selected = (next.values + retained.values).flatMap { it.services.keys }.toSet()
            put("serviceOwners", JsonObject(selected.associateWith { id ->
                val owner = serviceOwners.getValue(id)
                buildJsonObject {
                    put("packageName", owner.packageName)
                    put("certificate", owner.certificate)
                }
            }))
            put("agents", active)
            put("revoked", inactive)
            put("closed", JsonObject(closed.filterValues { it != Status.EXPIRED }.mapValues { JsonPrimitive(it.value.name) }))
        }
        val bytes = buildJsonObject {
            put("sha256", sha256(BoundedJson.canonical(record)))
            put("record", record)
        }.toUtf8()
        val temporary = File(file.path + ".tmp")
        val added = next.values.filter { it.trusted && it.id !in grants }
        try {
            added.forEach { permits.create(it.id) }
            if (bytes.size > MAX_BYTES) throw IOException("too many agents")
            temporary.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            added.forEach { permits.withdraw(it.id) }
            telemetry.failure("agent_store", e)
            return false
        }
        hasStoredRecord = true
        syncDirectory()
        grants.values.filter { it.trusted && it.id !in next }.forEach { permits.withdraw(it.id) }
        revoked = retained
        grants = next
        unsaved = false
        return true
    }

    private fun syncDirectory() {
        try {
            // Without this, a power failure may bring the previous record back.
            FileChannel.open(file.absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: IOException) {
            // The new record is in place, so the decision counts.
            telemetry.failure("agent_store", e)
        }
    }

    /** Nobody is allowed when the record is damaged or from a version that may mean something else by it. */
    private fun load() {
        if (!hasStoredRecord) return
        try {
            if (file.length() > MAX_BYTES) throw MalformedJsonException("too large")
            val json = BoundedJson.parseObject(file.readBytes(), MAX_BYTES)
            val record = json["record"] as? JsonObject ?: throw MalformedJsonException("no record")
            if (json.string("sha256") != sha256(BoundedJson.canonical(record))) throw MalformedJsonException("wrong digest")
            if (record["version"] != JsonPrimitive(RECORD_VERSION)) throw MalformedJsonException("unknown version")
            serviceOwners = (record.getValue("serviceOwners") as JsonObject).mapValues { (id, row) ->
                require(EnvelopeCodec.isValidId(id))
                row as JsonObject
                AppIdentity(requireNotNull(row.string("packageName")), requireNotNull(row.string("certificate")))
            }
            val active = (record["agents"] as JsonArray).map { decode(it as JsonObject) }
            require(active.count { !it.trusted } <= MAX_AGENTS)
            val decisions = record["closed"] as JsonObject
            require(decisions.size <= MAX_CLOSED)
            decisions.forEach { (digest, status) ->
                val result = Status.valueOf((status as JsonPrimitive).content)
                require((SECRET.matches(digest) || PAIRING_KEY.matches(digest)) && result in setOf(Status.DENIED, Status.REVOKED))
                closed[digest] = result
            }
            val saved = (record["revoked"] as JsonArray).map { decode(it as JsonObject) }
            require(saved.count { !it.trusted } <= MAX_REVOKED)
            val all = active + saved
            require(all.count { it.trusted } <= MAX_TRUSTED)
            require(all.distinctBy { it.key }.size == all.size && all.distinctBy { it.id }.size == all.size)
            val (blocked, agents) = active.partition { it.trusted && !permits.valid(it.id) }
            permits.discardUnused(agents.filter { it.trusted }.map { it.id })
            revoked = (saved + blocked).associateBy { it.key }
            grants = agents.associateBy { it.id }
        } catch (e: Exception) {
            damaged = true
            serviceOwners = emptyMap()
            closed.clear()
            // The message could quote the content.
            telemetry.event("internal_error", "where" to "agent_store", "code" to "DAMAGED", "cause" to e.javaClass.simpleName)
        }
    }

    private fun decode(json: JsonObject): Agent {
        fun field(name: String) = json.string(name) ?: throw MalformedJsonException("$name is missing")
        val services = (json["services"] as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        if (!services.all(EnvelopeCodec::isValidId)) throw MalformedJsonException("services are invalid")
        val uid = (json["uid"] as? JsonPrimitive)?.intOrNull ?: throw MalformedJsonException("uid is missing")
        val owner = if ("packageName" in json) {
            AppIdentity(field("packageName"), field("certificate").also { require(SECRET.matches(it)) })
        } else null
        val digest = if (json["trusted"] == JsonPrimitive(true)) {
            require(owner != null && "digest" !in json)
            null
        } else field("digest").also { require(SECRET.matches(it)) }
        return Agent(field("id"), field("name"), uid, digest, services.associateWith { Selection(0, serviceOwners.getValue(it)) }, owner)
    }

    private companion object {
        /** 32 random bytes. */
        val SECRET = Regex("[0-9a-f]{64}")
        val PAIRING_KEY = Regex("[0-9a-f]{64}:[0-9a-f]{64}")

        fun pairingKey(digest: String, owner: AppIdentity?) =
            if (owner == null) digest else digest + ":" + sha256(owner.packageName + ":" + owner.certificate)

        fun appKey(owner: AppIdentity) = pairingKey(sha256("app"), owner)

        const val REQUEST_MILLIS = 5 * 60_000L
        const val MAX_REQUESTS = 16
        const val MAX_REQUESTS_PER_UID = 2
        const val ATTEMPT_WINDOW_MILLIS = 10 * 60_000L
        const val MAX_ATTEMPTS = 6
        const val MAX_AGENTS = 64
        const val MAX_REVOKED = 64
        const val MAX_STREAMS = 16
        const val MAX_STREAMS_PER_AGENT = 4
        const val MAX_CLOSED = 128
        const val MAX_NAMES = 128
        const val MAX_AGENT_BYTES = 128 * 1024
        const val MAX_TRUSTED_BYTES = 64 * 1024
        const val MAX_BYTES = MAX_AGENT_BYTES + MAX_TRUSTED_BYTES + 64 * 1024 + 24 * 1024 + 384 * 1024
        const val MAX_TRUSTED = 32
        const val RECORD_VERSION = 4
    }
}

private const val MAX_NAME_LENGTH = 48
private const val MAX_NAME_INPUT = 200

/** Hangul fillers: letters to Unicode, but nothing on the screen. */
private const val BLANK_LETTERS = "\u115F\u1160\u3164\uFFA0"
/** Without markup and without differences the user cannot see. */
internal fun readableName(name: String): String = Normalizer.normalize(name.take(MAX_NAME_INPUT), Normalizer.Form.NFKC)
    .map { if (it.isWhitespace()) ' ' else it }
    .filter { (it.isLetterOrDigit() && it !in BLANK_LETTERS) || it in " ._-" }
    .joinToString("").replace(Regex(" +"), " ").trim().take(MAX_NAME_LENGTH).trim()
