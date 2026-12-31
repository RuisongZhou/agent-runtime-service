package com.kylinos.ai.capability.console

import com.kylinos.ai.capability.contract.ErrorCodes
import kotlinx.serialization.json.JsonObject

internal enum class Level(val label: String) { INFO("信息"), WARN("警告"), ERROR("错误") }

/** One entry of a list that goes on by itself: a small line with [meta] and [tag], and the [body] below. */
internal data class StreamItem(val key: String, val meta: String, val tag: String, val body: String, val level: Level = Level.INFO) {
    override fun toString() = "$meta  $tag  $body"

    /** All of the words have to be there, in any order. */
    fun matches(words: List<String>) = words.all { word -> listOf(body, tag, meta).any { it.contains(word, ignoreCase = true) } }
}

internal fun wordsOf(filter: String) = filter.split(' ', '\u3000').filter { it.isNotEmpty() }

/** What callers are known by. [services] are the Services that each installed app provides. */
internal data class Naming(val services: Map<String, List<String>> = emptyMap(), val access: AgentAccess? = null) {
    constructor(snapshot: JsonObject, access: AgentAccess?) : this(
        snapshot.rows("services").filter { "packageName" in it && "serviceId" in it }
            .groupBy({ it.value("packageName")!! }, { it.value("serviceId")!! }),
        access,
    )

    /** The Runtime knows the app, but not which part of it made the call, so all its Services are named. */
    fun caller(id: String?, packageName: String?): String? {
        if (id == null) return null
        val name = if (packageName != null && id == "android:u0:$packageName") packageName else callerLabel(id, access)
        val own = services[packageName].orEmpty()
        return if (own.isEmpty()) name else "$name（提供 ${own.joinToString("、")}）"
    }
}

/** The calls under way first, then everybody who is connected. */
internal fun connectionItems(snapshot: JsonObject, access: AgentAccess?) = buildList {
    val naming = Naming(snapshot, access)
    fun omitted(key: String, label: String) = snapshot.number("${key}Omitted")?.let {
        add(StreamItem("omitted:$key", "", "未列出", "另有 $it 项$label 超出快照容量", Level.WARN))
    }
    for (call in snapshot.rows("calls")) {
        val target = "${call.value("serviceId")} / ${call.value("capabilityId")}"
        add(StreamItem("call:${call.value("invocationId")}", duration(call.number("elapsedMillis") ?: 0),
            if (call.value("phase") == "pending") "等待派发" else "执行中",
            "${naming.caller(call.value("callerId"), call.value("callerPackage"))}  →  $target"))
    }
    omitted("calls", "调用")
    // Virtual machines have entries of their own.
    val callers = snapshot.rows("connections").filter { it.value("kind") != "guest" }.groupBy { it.value("callerId") }
    for ((id, connections) in callers) {
        val calls = connections.sumOf { it.number("calls") ?: 0 }
        val details = listOfNotNull(
            duration(connections.maxOf { it.number("elapsedMillis") ?: 0 }),
            if (connections.size > 1) "${connections.size} 条连接" else null,
            if (calls > 0) "$calls 项调用进行中" else null,
        )
        add(StreamItem("caller:$id", details.joinToString(" · "), "已连接", naming.caller(id, connections.first().value("callerPackage")).orEmpty()))
    }
    omitted("connections", "调用方连接")
    for (guest in snapshot.rows("guests")) {
        add(StreamItem("guest:${guest.value("id")}", "${guest.number("streams")} 路连接", "虚拟机", guest.value("id").orEmpty()))
    }
    omitted("guests", "虚拟机连接")
}

private val eventTitles = mapOf(
    "runtime_started" to "Runtime 已启动", "catalog_changed" to "Service 目录已更新", "connected" to "调用方已连接", "disconnected" to "调用方已断开",
    "binding_ready" to "已连接 Service", "binding_released" to "Service 空闲，已断开连接", "binding_lost" to "Service 连接中断",
    "subscription_opened" to "开始订阅", "subscription_closed" to "订阅结束",
    "internal_error" to "Runtime 内部错误", "service_records_damaged" to "Service 记录损坏", "invalid_service_signers" to "可信证书配置有误",
    "guest_endpoint_ready" to "虚拟机通道已就绪", "guest_stream_failed" to "虚拟机通道故障", "guest_refused" to "虚拟机连接被拒绝",
    "contract_conflict" to "服务契约冲突", "call_refused" to "调用被拒绝", "cancel_not_delivered" to "取消发送失败",
    "hold_state_missing" to "占用状态缺失", "hold_acquired" to "取得占用", "hold_released" to "释放占用", "hold_check_finished" to "占用核对结束",
    "hold_recovery" to "Runtime 重启，核对原有占用", "hold_release_ignored" to "忽略过期的占用释放",
    "agent_requested" to "智能体申请接入", "agent_allowed" to "已允许智能体接入", "agent_denied" to "已拒绝智能体接入",
    "agent_removed" to "已移出受信名单", "agent_changed" to "已修改智能体的服务", "agent_revoked" to "已撤销智能体接入", "agent_restored" to "已恢复智能体接入",
)
private val warnings = setOf(
    "binding_lost", "guest_stream_failed", "guest_refused", "call_refused", "cancel_not_delivered", "invalid_service_signers", LogBuffer.MISSED,
)
private val errors = setOf("internal_error", "contract_conflict", "hold_state_missing", "service_records_damaged")

internal fun logItem(entry: LogEntry, naming: Naming): StreamItem {
    val fields = entry.fields
    val code = fields.value("code")
    val level = when {
        entry.kind in errors || code == ErrorCodes.INTERNAL -> Level.ERROR
        entry.kind in warnings || code != null && code != ErrorCodes.CANCELLED || "suspended" in fields -> Level.WARN
        else -> Level.INFO
    }
    val caller = naming.caller(fields.value("caller"), fields.value("package"))
    val target = listOfNotNull(fields.value("service"), fields.value("capability")).joinToString(" / ").ifEmpty { null }
    val details = when (entry.kind) {
        "call_settled" -> listOfNotNull(
            "$caller  →  $target",
            when (fields.value("status")) {
                "ok" -> "成功"
                "accepted" -> "已受理"
                "error" -> "失败"
                else -> "结果未知"
            },
            fields.number("elapsed")?.let { "耗时 ${if (it < 1000) "$it 毫秒" else duration(it)}" },
            if (code == ErrorCodes.DEADLINE_EXCEEDED) "$code（超时）" else code,
        )
        LogBuffer.MISSED -> listOf("日志过多，中间有 ${fields.number("count")} 条没有读到")
        "catalog_changed" -> listOfNotNull(
            title(entry), "共 ${fields.value("services")} 个",
            *listOf("added" to "新增", "changed" to "更新", "removed" to "移除", "issues" to "未接入").map { (key, label) ->
                fields.number(key)?.takeIf { it > 0 }?.let { "$label $it" }
            }.toTypedArray(),
        )
        else -> listOfNotNull(
            title(entry), listOfNotNull(caller, target).joinToString("  →  ").ifEmpty { null },
            code, fields.value("where"), fields.value("reason"), fields.value("suspended"), fields.value("cause"),
        )
    }
    return StreamItem("log:${entry.id}", entry.time?.let(::localTime).orEmpty(), level.label, details.joinToString(" · "), level)
}

/** A kind that this version does not know is shown as it is. */
private fun title(entry: LogEntry) = eventTitles[entry.kind] ?: entry.kind ?: "未知事件"

/** Entries do not change, so their text is only made again when somebody is known by another name. */
internal class LogLines {
    private var naming = Naming()
    private val known = HashMap<Long, StreamItem>()

    fun of(entries: List<LogEntry>, naming: Naming): List<StreamItem> {
        if (naming != this.naming) known.clear()
        this.naming = naming
        val items = entries.map { entry -> known.getOrPut(entry.id) { logItem(entry, naming) } }
        if (known.size > 2 * LogBuffer.MAX_ENTRIES) known.keys.retainAll(entries.map { it.id }.toSet())
        return items
    }
}
