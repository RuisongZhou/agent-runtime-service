package dev.moss.runtime.policy

import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.CapabilityDeclaration
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.EnvelopeCodec
import dev.moss.runtime.contract.MalformedJsonException
import dev.moss.runtime.contract.Operation
import dev.moss.runtime.contract.sha256
import dev.moss.runtime.contract.string
import dev.moss.runtime.contract.toUtf8
import dev.moss.runtime.observe.Telemetry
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Access of agents that run in other apps, which have neither the signature nor a permission.
 *
 * An agent presents a secret it made up itself. An unknown secret only leads to a request with a random
 * code. The user compares the code on both sides, selects Services and decides. The grant belongs to
 * the secret and to the UID that presented it, so a copied secret is useless in another app. The name
 * is what the agent calls itself and decides nothing.
 *
 * Secrets are kept as digests. Neither they nor the codes are logged.
 */
internal class Pairings(
    private val file: File,
    private val telemetry: Telemetry,
    /** Monotonic milliseconds. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val saveRetryMillis: Long = 30_000,
) : CallerPolicy {
    /** Each Service has a number that is new whenever the user adds it, also when it was there before. */
    private class Agent(val id: String, val name: String, val uid: Int, val digest: String, val services: Map<String, Long>)
    private class Request(val agent: Agent, val code: String, val expires: Long)

    /** Wire values of `pairResult`. */
    enum class Status { ALLOWED, PENDING, DENIED, EXPIRED, REVOKED, INVALID, BUSY }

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

    /** By digest, like [closed]. */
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
        caller.kind != Caller.Kind.AGENT || grants[caller.callerId]?.services?.containsKey(entry.serviceId) == true

    override fun permit(caller: Caller): Permit {
        if (caller.kind != Caller.Kind.AGENT) return super.permit(caller)
        val then = grants[caller.callerId]?.services.orEmpty()
        return Permit { _, entry, _ ->
            val addition = then[entry.serviceId]
            addition != null && addition == grants[caller.callerId]?.services?.get(entry.serviceId)
        }
    }

    override fun admits(caller: Caller): Boolean = caller.kind != Caller.Kind.AGENT || caller.callerId in grants

    private fun newId() = "${ContractNames.AGENT_CALLER_PREFIX}${UUID.randomUUID()}"

    /** [renew] asks again after a request or a grant ended. Without it the agent only learns how it ended. */
    @Synchronized
    fun present(uid: Int, secret: String, name: String, renew: Boolean, checkOnly: Boolean = false, stream: Closeable): Reply {
        if (!SECRET.matches(secret)) return Reply(Status.INVALID)
        expire()
        val digest = sha256(secret)
        val grant = grants.values.find { it.digest == digest }
        val request = requests[digest]
        if ((grant ?: revoked[digest] ?: request?.agent)?.let { it.uid != uid } == true) return Reply(Status.INVALID)
        if (grant != null) {
            val own = streams[grant.id].orEmpty()
            if (own.size >= MAX_STREAMS_PER_AGENT || streams.values.sumOf { it.size } >= MAX_STREAMS) return Reply(Status.BUSY)
            streams.getOrPut(grant.id, ::mutableSetOf).add(stream)
            return Reply(Status.ALLOWED, caller = Caller(grant.id, Caller.Kind.AGENT, diagnostics = false))
        }
        if (request != null) return Reply(Status.PENDING, request.code)
        if (!renew || checkOnly) {
            if (digest in revoked) return Reply(Status.REVOKED)
            closed[digest]?.let { return Reply(it) }
            if (checkOnly) return Reply(Status.REVOKED)
        }
        if (!mayAsk(uid)) return Reply(Status.BUSY)
        val agent = Agent(newId(), readable(name), uid, digest, emptyMap())
        val code = generateSequence { random.nextInt(1_000_000).toString().padStart(6, '0') }
            .first { code -> requests.values.none { it.code == code } }
        closed.remove(digest)
        requests[digest] = Request(agent, code, now() + REQUEST_MILLIS)
        report("agent_requested", agent)
        return Reply(Status.PENDING, code)
    }

    /** Without markup and without differences the user cannot see. */
    private fun readable(name: String): String = Normalizer.normalize(name.take(MAX_NAME_INPUT), Normalizer.Form.NFKC)
        .map { if (it.isWhitespace()) ' ' else it }
        .filter { (it.isLetterOrDigit() && it !in BLANK_LETTERS) || it in " ._-" }
        .joinToString("").replace(Regex(" +"), " ").trim().take(MAX_NAME_LENGTH).trim()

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

    fun allow(id: String, code: String, services: Set<String>, available: Set<String>): Outcome = decide(id) {
        val agent = requestOf(id, code)?.agent ?: return@decide Outcome.GONE
        if (services.isEmpty() || !available.containsAll(services)) return@decide Outcome.INVALID
        grant(agent.with(services), "agent_allowed")
    }

    private fun grant(agent: Agent, event: String): Outcome {
        if (grants.size >= MAX_AGENTS) return Outcome.FULL
        if (!save(grants + (agent.id to agent), revoked - agent.digest)) return Outcome.FAILED
        requests.remove(agent.digest)
        report(event, agent)
        return Outcome.DONE
    }

    fun deny(id: String, code: String): Outcome = decide(id) {
        val agent = requestOf(id, code)?.agent ?: return@decide Outcome.GONE
        requests.remove(agent.digest)
        close(agent, Status.DENIED)
        // Without the record, the agent may ask once more after a restart. It gains nothing else.
        save(grants)
        report("agent_denied", agent)
        Outcome.DONE
    }

    /** A Service the agent already has may stay selected while it is not installed. */
    fun change(id: String, services: Set<String>, available: Set<String>): Outcome = decide(id) {
        val agent = grants[id] ?: return@decide Outcome.GONE
        if (services.isEmpty() || !(available + agent.services.keys).containsAll(services)) return@decide Outcome.INVALID
        if (!save(grants + (id to agent.with(services)))) return@decide Outcome.FAILED
        report("agent_changed", agent)
        Outcome.DONE
    }

    fun revoke(id: String): Outcome = decide(id) {
        val agent = grants[id] ?: return@decide Outcome.GONE
        grants = grants - id
        revoked = revoked + (agent.digest to agent)
        if (revoked.size > MAX_REVOKED) {
            val oldest = revoked.values.first()
            revoked = revoked - oldest.digest
            close(oldest, Status.REVOKED)
        }
        val saved = save(grants)
        report("agent_revoked", agent)
        if (saved) return@decide Outcome.DONE
        saveLater()
        Outcome.FAILED
    }

    fun restore(id: String): Outcome = decide(id) {
        val previous = revoked.values.find { it.id == id } ?: return@decide Outcome.GONE
        val agent = Agent(newId(), previous.name, previous.uid, previous.digest, emptyMap())
        grant(agent.with(previous.services.keys), "agent_restored")
    }

    fun forgetRevoked(id: String): Outcome = decide(id) {
        val previous = revoked.values.find { it.id == id } ?: return@decide Outcome.GONE
        if (save(grants, revoked - previous.digest)) Outcome.DONE else Outcome.FAILED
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

    private inline fun decide(id: String, action: () -> Outcome): Outcome = synchronized(decisions) {
        val before = grants
        val outcome = synchronized(this) {
            expire()
            action()
        }
        // Without the inner lock, because connections take their own.
        if (grants !== before) onChange(id, before[id]?.services?.keys.orEmpty() - grants[id]?.services?.keys.orEmpty())
        outcome
    }

    private fun requestOf(id: String, code: String) = requests.values.find { it.agent.id == id && it.code == code }

    private fun Agent.with(selected: Set<String>) = Agent(id, name, uid, digest, selected.associateWith { services[it] ?: ++additions })

    private fun expire() {
        val time = now()
        requests.values.filter { it.expires <= time }.forEach {
            requests.remove(it.agent.digest)
            close(it.agent, Status.EXPIRED)
        }
    }

    private fun close(agent: Agent, status: Status) {
        if (agent.digest in revoked) return
        closed.remove(agent.digest)
        closed[agent.digest] = status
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
            more()
        }
        return buildJsonObject {
            put("requests", JsonArray(requests.values.map { describe(it.agent) { put("code", it.code) } }))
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
        fun encode(agents: Collection<Agent>) = buildJsonArray {
            agents.forEach { agent ->
                add(buildJsonObject {
                    put("id", agent.id)
                    put("name", agent.name)
                    put("uid", agent.uid)
                    put("digest", agent.digest)
                    put("services", JsonArray(agent.services.keys.map(::JsonPrimitive)))
                })
            }
        }
        val active = encode(next.values)
        val inactive = encode(retained.values)
        if ((active + inactive).sumOf { it.jsonObject.toUtf8().size } > MAX_AGENT_BYTES) return false
        val record = buildJsonObject {
            put("version", RECORD_VERSION)
            put("agents", active)
            put("revoked", inactive)
            put("closed", JsonObject(closed.filterValues { it != Status.EXPIRED }.mapValues { JsonPrimitive(it.value.name) }))
        }
        val bytes = buildJsonObject {
            put("sha256", sha256(BoundedJson.canonical(record)))
            put("record", record)
        }.toUtf8()
        val temporary = File(file.path + ".tmp")
        try {
            if (bytes.size > MAX_BYTES) throw IOException("too many agents")
            temporary.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            telemetry.failure("agent_store", e)
            return false
        }
        try {
            // Without this, a power failure may bring the previous record back.
            FileChannel.open(file.absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: IOException) {
            // The new record is in place, so the decision counts.
            telemetry.failure("agent_store", e)
        }
        revoked = retained
        grants = next
        unsaved = false
        return true
    }

    /** Nobody is allowed when the record is damaged or from a version that may mean something else by it. */
    private fun load() {
        if (!file.exists()) return
        try {
            if (file.length() > MAX_BYTES) throw MalformedJsonException("too large")
            val json = BoundedJson.parseObject(file.readBytes(), MAX_BYTES)
            val record = json["record"] as? JsonObject ?: throw MalformedJsonException("no record")
            if (json.string("sha256") != sha256(BoundedJson.canonical(record))) throw MalformedJsonException("wrong digest")
            // The first records did not name their version.
            val version = record["version"]
            if (version != null && version != JsonPrimitive(1) && version != JsonPrimitive(RECORD_VERSION)) throw MalformedJsonException("unknown version")
            val active = (record["agents"] as JsonArray).map { decode(it as JsonObject) }
            require(active.size <= MAX_AGENTS)
            val agents = active.associateBy { it.id }
            val decisions = record["closed"] as JsonObject
            require(decisions.size <= MAX_CLOSED)
            decisions.forEach { (digest, status) ->
                val result = Status.valueOf((status as JsonPrimitive).content)
                require(SECRET.matches(digest) && result in setOf(Status.DENIED, Status.REVOKED))
                closed[digest] = result
            }
            if (version == JsonPrimitive(RECORD_VERSION)) {
                val saved = (record["revoked"] as JsonArray).map { decode(it as JsonObject) }
                require(saved.size <= MAX_REVOKED)
                val all = active + saved
                require(all.distinctBy { it.digest }.size == all.size && all.distinctBy { it.id }.size == all.size)
                revoked = saved.associateBy { it.digest }
            }
            grants = agents
        } catch (e: Exception) {
            closed.clear()
            // The message could quote the content.
            telemetry.event("internal_error", "where" to "agent_store", "code" to "DAMAGED", "cause" to e.javaClass.simpleName)
        }
    }

    private fun decode(json: JsonObject): Agent {
        fun field(name: String) = json.string(name) ?: throw MalformedJsonException("$name is missing")
        val services = (json["services"] as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        if (services.isEmpty() || !services.all(EnvelopeCodec::isValidId)) throw MalformedJsonException("services are invalid")
        val uid = (json["uid"] as? JsonPrimitive)?.intOrNull ?: throw MalformedJsonException("uid is missing")
        return Agent(field("id"), field("name"), uid, field("digest"), services.associateWith { 0L })
    }

    private companion object {
        /** 32 random bytes. */
        val SECRET = Regex("[0-9a-f]{64}")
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
        const val MAX_NAME_LENGTH = 48
        const val MAX_NAME_INPUT = 200

        /** Hangul fillers: letters to Unicode, but nothing on the screen. */
        const val BLANK_LETTERS = "\u115F\u1160\u3164\uFFA0"
        const val MAX_AGENT_BYTES = 128 * 1024
        const val MAX_BYTES = MAX_AGENT_BYTES + 16 * 1024
        const val RECORD_VERSION = 2
    }
}
