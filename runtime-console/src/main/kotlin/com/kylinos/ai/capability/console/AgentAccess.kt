package com.kylinos.ai.capability.console

import com.kylinos.ai.capability.contract.ContractNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AppChoice(val packageName: String, val uid: Int, val certificate: String, val label: String) {
    val fingerprint get() = certificate.uppercase().chunked(8).joinToString(" ")
}

internal data class ServiceChoice(
    val id: String,
    val name: String,
    val description: String?,
    val packageName: String? = null,
    val certificate: String? = null,
)

/** The Runtime reports it for a virtual machine, which has no UID on the host. */
internal const val GUEST_UID = -1

internal data class Choice(val id: String, val name: String, val detail: String)

/** Names are what agents call themselves. Only the code tells the user which one is asking. */
internal data class AgentRequest(val id: String, val uid: Int, val code: String)

/** An app that asked over Binder. The system vouches for its identity, so there is no code. */
internal data class AppRequest(val id: String, val app: AppChoice)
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
    val serviceRevision: String? = null,
    val serviceError: String? = null,
    val serviceApps: List<ServiceApp> = emptyList(),
    val appRequests: List<AppRequest> = emptyList(),
    /** Whether apps can be trusted before they ask. */
    val supportsPicker: Boolean = supportsTrust,
) {
    /** What the app of a decision asked for, as long as nobody has answered. */
    fun appRequest(decision: Decision) =
        if (decision.kind == Decision.Kind.TRUST) appRequests.find { it.app.packageName == decision.id && it.app == decision.app } else null

    /** Another certificate has to be taken off the list first, so that nobody replaces a trusted app unnoticed. */
    fun isReplacement(request: AppRequest) = trusted.values.any { it.packageName == request.app.packageName }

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

    fun serviceName(id: String): String {
        val service = services.find { it.id == id }
        if (service == null) {
            if (serviceRevision == null) return "$id（未安装）"
            val disabled = serviceApps.filter { it.state == ServiceApp.State.DISABLED }.flatMap { it.services }
                .singleOrNull { it.id == id && !it.occupied }
            return if (disabled == null) "$id（暂不可用）" else "${disabled.name}（已停用）"
        }
        return if (service.packageName != null && services.any { it.id != id && it.name == service.name }) {
            "${service.name}（${service.packageName}）"
        } else service.name
    }

    fun provider(decision: Decision) = serviceApps.singleOrNull { it.app == decision.app && it.app.packageName == decision.id }

    /**
     * What the dialog offers, always in the same order. A Service the agent already has stays in the list
     * while it is not installed, or saving would silently drop it.
     */
    fun offered(decision: Decision): List<Choice> {
        if (decision.kind == Decision.Kind.SERVICE_ALLOW) {
            if (!offersAgents(decision)) return emptyList()
            return agents.map { agent ->
                val owner = trusted[agent.id] ?: paired[agent.id]
                val source = owner?.packageName ?: if (agent.uid == GUEST_UID) "虚拟机" else "UID ${agent.uid}"
                val warning = if (agent.id in unverified) "（当前安装身份不符或无法核实）" else ""
                Choice(agent.id, label(agent.id), source + warning)
            }.sortedBy { it.id }
        }
        if (!decision.selectsServices) return emptyList()
        val held = if (decision.kind == Decision.Kind.CHANGE) agents.find { it.id == decision.id }?.services.orEmpty() else emptyList()
        val missing = held.filter { id -> services.none { it.id == id } }.map { Choice(it, serviceName(it), "保留勾选可在服务恢复后继续使用。") }
        val available = services.map { service ->
            val detail = listOfNotNull(service.packageName, service.description,
                service.certificate?.let { "签名证书 SHA-256  " + it.uppercase().chunked(8).joinToString(" ") }).joinToString("\n")
            Choice(service.id, service.name, detail.ifBlank { service.id })
        }
        return (available + missing).sortedBy { it.id }
    }

    fun offersAgents(decision: Decision) = decision.kind == Decision.Kind.SERVICE_ALLOW && enabled &&
        provider(decision)?.services.orEmpty().any { !it.occupied }

    /** Whether the user can still decide, and about the same request as when the dialog was opened. */
    fun accepts(decision: Decision) = decision.revision == serviceRevision && when (decision.kind) {
        Decision.Kind.SERVICE_ALLOW, Decision.Kind.SERVICE_DISABLE, Decision.Kind.SERVICE_ENABLE, Decision.Kind.SERVICE_REMOVE ->
            serviceRevision != null && decision.kind in provider(decision)?.actions.orEmpty()
        Decision.Kind.TRUST -> enabled && supportsTrust && decision.app?.packageName == decision.id && trusted.values.none { it.packageName == decision.id }
        Decision.Kind.RESTORE -> supportsTrust && decision.id in trusted && revoked.orEmpty().any { it.id == decision.id }
        Decision.Kind.REMOVE -> supportsTrust && decision.id in trusted
        Decision.Kind.ALLOW -> enabled && requests.any { it.id == decision.id && it.code == decision.code }
        Decision.Kind.CHANGE -> enabled && agents.any { it.id == decision.id }
        Decision.Kind.REVOKE -> agents.any { it.id == decision.id }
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
    val revision: String? = null,
) {
    enum class Kind(val confirm: String, val serviceAction: String? = null) {
        ALLOW("允许"), CHANGE("保存"), REVOKE("撤销接入"), TRUST("设为受信"), REMOVE("移出名单"), RESTORE("恢复接入"),
        SERVICE_ALLOW("允许", "allow"), SERVICE_DISABLE("停用", "disable"), SERVICE_ENABLE("重新启用", "enable"), SERVICE_REMOVE("移除记录", "remove"),
    }

    val selectsServices get() = kind == Kind.ALLOW || kind == Kind.CHANGE || kind == Kind.TRUST

    fun toggle(choice: String, on: Boolean) = copy(selected = if (on) selected + choice else selected - choice)

    fun encode() = buildJsonObject {
        put("kind", kind.name)
        put("id", id)
        put("code", code)
        revision?.let { put("revision", it) }
        app?.let {
            put("packageName", it.packageName)
            put("uid", it.uid)
            put("certificate", it.certificate)
            put("name", it.label)
        }
        put("selected", JsonArray(selected.map(::JsonPrimitive)))
    }.toString()

    fun isReady(access: AgentAccess?) = access?.accepts(this) == true && (!selectsServices || selected.isNotEmpty()) &&
        (revision == null || selected.isEmpty() || access.offered(this).map { it.id }.containsAll(selected))
}

internal fun decodeDecision(text: String): Decision? = runCatching {
    val json = Json.parseToJsonElement(text) as JsonObject
    val selected = (json.getValue("selected") as JsonArray).map { (it as JsonPrimitive).content }.toSet()
    Decision(Decision.Kind.valueOf(json.value("kind")!!), json.value("id")!!, json.value("code")!!, selected, json.appChoice(), json.value("revision"))
}.getOrNull()

private fun JsonObject.appChoice(field: String = "packageName") = value(field)?.let { AppChoice(it, number("uid")!!.toInt(), value("certificate")!!, value("name")!!) }

internal fun parseAccess(text: String?): AgentAccess? = runCatching {
    val json = Json.parseToJsonElement(text ?: return null) as JsonObject
    val schema = json.number("schemaVersion")
    require(schema == 1L || schema == 2L || schema == 3L)
    val managesServices = schema == 3L
    fun rows(key: String) = (json.getValue(key) as JsonArray).map { it as JsonObject }
    fun JsonObject.id() = value("id")!!
    fun JsonObject.uid() = number("uid")!!.toInt()
    fun JsonObject.serviceIds() = (getValue("services") as JsonArray).map { (it as JsonPrimitive).content }
    val agents = rows("agents")
    val revoked = json["revoked"]?.let { rows("revoked") }
    val records = agents + revoked.orEmpty()
    fun owners(field: String) = records.mapNotNull { agent -> agent.appChoice(field)?.let { agent.id() to it } }.toMap()
    val supportsTrust = schema >= 2L && json.value("supportsTrust") == "true"
    AgentAccess(
        supportsTrust = supportsTrust,
        serviceRevision = if (managesServices) json.requiredText("serviceRevision") else null,
        serviceError = if (managesServices) json.value("serviceError") else null,
        serviceApps = if (managesServices) rows("serviceApps").map { it.serviceApp() } else emptyList(),
        appRequests = json["appRequests"]?.let {
            rows("appRequests").map { request -> AppRequest(request.id(), requireNotNull(request.appChoice())) }
        }.orEmpty(),
        supportsPicker = supportsTrust && json.value("supportsPicker") != "false",
        trusted = owners("packageName"),
        paired = owners("pairedPackageName"),
        enabled = json.value("enabled") == "true",
        services = rows("services").map {
            ServiceChoice(it.id(), it.value("name")?.displayText()?.ifBlank { null } ?: it.id(), it.value("description")?.displayText(),
                if (managesServices) it.requiredText("packageName") else null, if (managesServices) it.requiredText("certificate") else null)
        },
        requests = rows("requests").map { AgentRequest(it.id(), it.uid(), it.value("code")!!) },
        agents = agents.map { agent ->
            AllowedAgent(agent.id(), agent.uid(), agent.number("streams")!!.toInt(), agent.serviceIds())
        },
        revoked = revoked?.map { agent -> RevokedAgent(agent.id(), agent.uid(), agent.serviceIds()) },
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
