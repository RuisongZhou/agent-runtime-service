package dev.moss.runtime.console

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A decision from the moment the dialog opens until the Runtime has answered. It outlives the window,
 * so an answer that arrives while the window is made again still reaches the user.
 */
internal class OpenDecision(decision: Decision, private var outcome: String? = null) {
    var decision = decision
        private set

    /** The Runtime is carrying it out. Nothing can be changed or called off meanwhile. */
    var sending = false
        private set

    /** Told about answers. Replaced by the window that shows this decision. */
    var changed: () -> Unit = {}

    /** The state that was known when the answer came. It says nothing about what followed. */
    private var before: AgentAccess? = null
    private var latest: AgentAccess? = null

    /** What became of a revocation that is in effect, but was not stored at first. */
    private enum class Record { MISSING, STORED, LOST }

    private var record = Record.MISSING
    private val unstored get() = outcome == FAILED && decision.kind == Decision.Kind.REVOKE

    val done get() = !sending && outcome == DONE

    /** The access has ended, so there is nothing left to decide. */
    val settled get() = !sending && unstored && record != Record.LOST

    val problem: String?
        get() = when {
            outcome == null || outcome == DONE -> null
            decision.kind == Decision.Kind.TRUST && outcome == GONE -> "应用身份已变化、已在名单中或无法核实。请重新选择。"
            decision.kind == Decision.Kind.TRUST && outcome == "full" -> "受信应用已达上限，请先移出其他应用。"
            unstored -> when (record) {
                Record.MISSING -> "已经停止接入，但还没有写入存储。Runtime 会自动重试保存，在此之前请不要重启设备。"
                Record.STORED -> "已经停止接入，并且已经保存。"
                Record.LOST -> "Runtime 在保存之前重启了，这次撤销没有保留，接入已经恢复。请重新撤销。"
            }
            else -> PROBLEMS[outcome] ?: "Runtime 没有保存成功，请重试。"
        }

    fun select(service: String, on: Boolean) {
        if (!sending) decision = decision.toggle(service, on)
    }

    /** [offered] are the Services in the dialog. What is gone cannot stay selected without being seen. */
    fun follow(access: AgentAccess?, offered: List<ServiceChoice>) {
        if (decision.selectsServices) {
            decision = decision.copy(selected = decision.selected.intersect(offered.map { it.id }.toSet()))
        }
        if (access == null) return
        latest = access
        if (sending || done) return
        val open = access.accepts(decision)
        if (!unstored) {
            if (!open) outcome = GONE
        } else if (access !== before) {
            record = when {
                // The Runtime ended before it could store the revocation, and started from the old record.
                open -> Record.LOST
                access.unsaved == false -> Record.STORED
                else -> Record.MISSING
            }
        }
    }

    fun send() {
        sending = true
    }

    fun answer(outcome: String) {
        sending = false
        this.outcome = outcome
        record = Record.MISSING
        before = latest
        changed()
    }

    /** What the page knows may be older than the answer that there is nothing to decide any more. */
    private val closed get() = sending || settled || outcome == GONE

    fun canConfirm(access: AgentAccess?) = !closed && decision.isReady(access)

    fun canDeny(access: AgentAccess?) = !closed && access?.accepts(decision) == true

    /** For the case that the process ends. Nobody would hear the answer to what is on its way then. */
    fun encode() = buildJsonObject {
        put("decision", decision.encode())
        (if (sending) LOST else outcome)?.let { put("outcome", it) }
    }.toString()

    companion object {
        /** Answers of the Runtime, and one for when there is none. */
        const val LOST = "lost"
        private const val DONE = "done"
        private const val GONE = "gone"
        private const val FAILED = "failed"
        private val PROBLEMS = mapOf(
            GONE to "这项申请或授权已经失效。请关闭后查看最新状态。",
            "full" to "已达到授权数量上限，请先撤销其他智能体的接入。",
            "invalid" to "所选服务已经变化，请重新选择。",
            LOST to "与 Runtime 的连接中断。请核对当前状态后再操作。",
        )

        fun decode(text: String): OpenDecision? = runCatching {
            val json = Json.parseToJsonElement(text) as JsonObject
            OpenDecision(decodeDecision(json.value("decision")!!)!!, json.value("outcome"))
        }.getOrNull()
    }
}
