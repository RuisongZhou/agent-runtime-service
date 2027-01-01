package com.kylinos.ai.capability.console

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
            outcome == STALE -> "服务或应用已变化。请关闭后重新核对，再做选择。"
            outcome == PARTIAL -> "应用已允许，但没有保存智能体的勾选。请在「智能体接入」中修改服务。"
            outcome == OCCUPIED -> "标识已被占用。请关闭后查看最新的服务状态。"
            decision.kind.serviceAction != null && outcome == GONE -> "应用已卸载、身份已变化或记录已失效。请关闭后重新核对。"
            decision.kind.serviceAction != null && outcome == "full" -> serviceWarning("full")
            decision.kind.serviceAction != null && outcome == FAILED -> serviceWarning("failed")
            decision.kind == Decision.Kind.TRUST && outcome == GONE -> "应用身份已变化、已在名单中或无法核实。请重新选择。"
            decision.kind == Decision.Kind.TRUST && outcome == "full" -> "受信应用已达上限，请先移出其他应用。"
            unstored -> when (record) {
                Record.MISSING -> "已经停止接入，但还没有写入存储。Runtime 会自动重试保存，在此之前请不要重启设备。"
                Record.STORED -> "已经停止接入，并且已经保存。"
                Record.LOST -> "Runtime 在保存之前重启了，这次撤销没有保留，接入已经恢复。请重新撤销。"
            }
            else -> PROBLEMS[outcome] ?: "Runtime 没有保存成功，请重试。"
        }

    fun select(choice: String, on: Boolean) {
        if (!closed) decision = decision.toggle(choice, on)
    }

    fun follow(access: AgentAccess?, offered: List<Choice>) {
        if (access == null) return
        latest = access
        if (sending || (closed && !unstored)) return
        if (!unstored && decision.revision != access.serviceRevision) {
            outcome = STALE
            return
        }
        if (decision.selectsServices || decision.kind == Decision.Kind.SERVICE_ALLOW) {
            decision = decision.copy(selected = decision.selected.intersect(offered.map { it.id }.toSet()))
        }
        if (!unstored) {
            if (!access.accepts(decision)) outcome = GONE
        } else if (access !== before) {
            record = when {
                // The Runtime ended before it could store the revocation, and started from the old record.
                access.agents.any { it.id == decision.id } -> Record.LOST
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
    val closed get() = sending || done || settled || outcome == GONE || outcome == STALE || outcome == PARTIAL ||
        outcome == OCCUPIED || (outcome == LOST && decision.revision != null) ||
        (decision.kind.serviceAction != null && (outcome == FAILED || outcome == "full"))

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
        private const val PARTIAL = "partial"
        private const val OCCUPIED = "occupied"
        private const val STALE = "stale"
        private val PROBLEMS = mapOf(
            GONE to "这项申请或授权已经失效。请关闭后查看最新状态。",
            "full" to "已达到授权数量上限，请先撤销其他智能体的接入。",
            "invalid" to "所选服务已经变化，请重新选择。",
            LOST to "与 Runtime 的连接中断。请核对当前状态后再操作。",
        )

        fun decode(text: String): OpenDecision? = runCatching {
            val json = Json.parseToJsonElement(text) as JsonObject
            val decision = decodeDecision(json.value("decision") ?: return null) ?: return null
            OpenDecision(decision, json.value("outcome"))
        }.getOrNull()
    }
}
