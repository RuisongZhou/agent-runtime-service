package dev.moss.runtime.console

import dev.moss.runtime.contract.ContractNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AppChoice(val packageName: String, val uid: Int, val certificate: String, val label: String) {
    val fingerprint get() = certificate.uppercase().chunked(8).joinToString(" ")
}

internal data class ServiceChoice(val id: String, val name: String, val description: String?)

/** Names are what agents call themselves. Only the code tells the user which one is asking. */
internal data class AgentRequest(val id: String, val uid: Int, val code: String)
internal data class RevokedAgent(val id: String, val uid: Int, val services: List<String>)
internal data class AllowedAgent(val id: String, val uid: Int, val streams: Int, val services: List<String>)

/** What the user can decide about, as the Runtime reported it last. */
internal data class AgentAccess(
    val enabled: Boolean,
    val services: List<ServiceChoice>,
    val requests: List<AgentRequest>,
    val agents: List<AllowedAgent>,
    /** A revocation is in effect, but would not survive a restart yet. Null when the Runtime does not tell. */
    val unsaved: Boolean?,
    private val names: Map<String, String>,
    val revoked: List<RevokedAgent>? = null,
    val supportsTrust: Boolean = false,
    val trusted: Map<String, AppChoice> = emptyMap(),
    val paired: Map<String, AppChoice> = emptyMap(),
    val unverified: Set<String> = emptySet(),
) {
    /** Names are not unique, so equal ones get as much of the end of their ID as it takes to tell them apart. */
    fun label(id: String): String {
        val name = nameOf(id)
        val others = names.keys.filter { it != id && nameOf(it) == name }
        if (id in names && others.isEmpty()) return name
        val length = generateSequence(SUFFIX) { it + SUFFIX }
            .first { length -> length >= id.length || others.none { it.ending(length) == id.ending(length) } }
        return "$name（${id.ending(length)}）"
    }

    private fun nameOf(id: String) = names[id]?.ifBlank { null } ?: UNNAMED

    fun serviceName(id: String) = services.find { it.id == id }?.name ?: "$id（未安装）"

    /**
     * What the dialog offers, always in the same order. A Service the agent already has stays in the list
     * while it is not installed, or saving would silently drop it.
     */
    fun offered(decision: Decision): List<ServiceChoice> {
        val held = agents.find { it.id == decision.id }?.services.orEmpty()
        val missing = held.filter { id -> services.none { it.id == id } }.map { ServiceChoice(it, serviceName(it), null) }
        return (services + missing).sortedBy { it.id }
    }

    /** Whether the user can still decide, and about the same request as when the dialog was opened. */
    fun accepts(decision: Decision) = when (decision.kind) {
        Decision.Kind.TRUST -> enabled && supportsTrust && decision.app?.packageName == decision.id && trusted.values.none { it.packageName == decision.id }
        Decision.Kind.RESTORE -> supportsTrust && decision.id in trusted && revoked.orEmpty().any { it.id == decision.id }
        Decision.Kind.REMOVE -> supportsTrust && decision.id in trusted
        Decision.Kind.ALLOW -> requests.any { it.id == decision.id && it.code == decision.code }
        Decision.Kind.CHANGE, Decision.Kind.REVOKE -> agents.any { it.id == decision.id }
    }

    private companion object {
        const val UNNAMED = "未命名智能体"
    }
}

private const val SUFFIX = 4
private fun String.ending(length: Int) = removePrefix(ContractNames.AGENT_CALLER_PREFIX).takeLast(length)

/** What the user is about to decide. The code is the one the user sees, so a later request cannot take its place. */
internal data class Decision(
    val kind: Kind,
    val id: String,
    val code: String = "",
    val selected: Set<String> = emptySet(),
    val app: AppChoice? = null,
) {
    enum class Kind { ALLOW, CHANGE, REVOKE, TRUST, REMOVE, RESTORE }

    val selectsServices get() = kind == Kind.ALLOW || kind == Kind.CHANGE || kind == Kind.TRUST

    fun toggle(service: String, on: Boolean) = copy(selected = if (on) selected + service else selected - service)

    fun encode() = buildJsonObject {
        put("kind", kind.name)
        put("id", id)
        put("code", code)
        app?.let {
            put("packageName", it.packageName)
            put("uid", it.uid)
            put("certificate", it.certificate)
            put("name", it.label)
        }
        put("selected", JsonArray(selected.map(::JsonPrimitive)))
    }.toString()

    fun isReady(access: AgentAccess?) = access?.accepts(this) == true && (!selectsServices || selected.isNotEmpty())
}

internal fun decodeDecision(text: String): Decision? = runCatching {
    val json = Json.parseToJsonElement(text) as JsonObject
    val selected = (json.getValue("selected") as JsonArray).map { (it as JsonPrimitive).content }.toSet()
    Decision(Decision.Kind.valueOf(json.value("kind")!!), json.value("id")!!, json.value("code")!!, selected, json.appChoice())
}.getOrNull()

private fun JsonObject.appChoice(field: String = "packageName") = value(field)?.let { AppChoice(it, number("uid")!!.toInt(), value("certificate")!!, value("name")!!) }

internal fun parseAccess(text: String?): AgentAccess? = runCatching {
    val json = Json.parseToJsonElement(text!!) as JsonObject
    val schema = json.number("schemaVersion")
    require(schema == 1L || schema == ContractNames.AGENT_ACCESS_SCHEMA.toLong())
    fun rows(key: String) = (json.getValue(key) as JsonArray).map { it as JsonObject }
    fun JsonObject.id() = value("id")!!
    fun JsonObject.uid() = number("uid")!!.toInt()
    fun JsonObject.serviceIds() = (getValue("services") as JsonArray).map { (it as JsonPrimitive).content }
    val records = rows("agents") + json["revoked"]?.let { rows("revoked") }.orEmpty()
    fun owners(field: String) = records.mapNotNull { agent -> agent.appChoice(field)?.let { agent.id() to it } }.toMap()
    AgentAccess(
        supportsTrust = schema == ContractNames.AGENT_ACCESS_SCHEMA.toLong() && json.value("supportsTrust") == "true",
        trusted = owners("packageName"),
        paired = owners("pairedPackageName"),
        enabled = json.value("enabled") == "true",
        services = rows("services").map { ServiceChoice(it.id(), it.value("name") ?: it.id(), it.value("description")) },
        requests = rows("requests").map { AgentRequest(it.id(), it.uid(), it.value("code")!!) },
        agents = rows("agents").map { agent ->
            AllowedAgent(agent.id(), agent.uid(), agent.number("streams")!!.toInt(), agent.serviceIds())
        },
        revoked = json["revoked"]?.let {
            rows("revoked").map { agent -> RevokedAgent(agent.id(), agent.uid(), agent.serviceIds()) }
        },
        unsaved = json.value("unsaved")?.toBooleanStrictOrNull(),
        names = (json.getValue("names") as JsonObject).mapValues { (it.value as JsonPrimitive).content },
    )
}.getOrNull()

/** Agents by name, everybody else by ID. */
internal fun callerLabel(id: String, access: AgentAccess?) = when {
    !id.startsWith(ContractNames.AGENT_CALLER_PREFIX) -> id
    access == null -> "智能体（${id.ending(SUFFIX)}）"
    else -> access.label(id)
}

/** Two groups are easier to compare. */
internal fun readableCode(code: String) = if (code.length == 6) "${code.take(3)} ${code.drop(3)}" else code
