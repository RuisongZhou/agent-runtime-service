package com.kylinos.ai.capability.console

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** The [key] stays the same while the text of a row changes. */
internal data class Row(val title: String, val detail: String = "", val warning: Boolean = false, val key: String = title)

internal fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private fun localTime(value: String) = runCatching { clock.format(Instant.parse(value)) }.getOrDefault(value)

private val pretty = Json { prettyPrint = true }

/** Made from the diagnostics alone, so codes and other details of agents cannot get in. */
internal fun diagnosticText(state: ConsoleState, consoleVersion: String) = buildString {
    appendLine("Runtime 管理 $consoleVersion")
    appendLine("Runtime APK ${state.installedVersion ?: "—"}  ${state.availability.title}")
    append(state.snapshot?.let { pretty.encodeToString(JsonObject.serializer(), it) } ?: state.availability.detail)
}

internal fun duration(millis: Long): String {
    val seconds = millis / 1000
    val hours = seconds / 3600
    return listOfNotNull(
        if (hours > 0) "$hours 小时" else null,
        if (seconds >= 60) "${seconds / 60 % 60} 分" else null,
        "${seconds % 60} 秒",
    ).joinToString(" ")
}

private fun MutableList<Row>.omitted(snapshot: JsonObject, key: String, label: String) {
    snapshot.number("${key}Omitted")?.let { add(Row("另有 $it 项$label 超出快照容量", warning = true, key = "omitted:$key")) }
}

private val issueTitles = mapOf(
    "RESERVED_SERVICE_ID" to "短标识仅限可信签名的应用，第三方请使用域名倒写，如 com.example.books",
    "UNTRUSTED" to "服务未启用", "PERMISSION_MISMATCH" to "绑定权限不符", "INVALID_DESCRIPTOR" to "描述文件无效",
    "UNSUPPORTED_SPI" to "接口版本不兼容", "DUPLICATE_SERVICE_ID" to "标识已被占用", "UNKNOWN_RESOURCE" to "资源未注册",
    "CONTRACT_CONFLICT" to "实际能力与声明不符",
)

internal fun catalogRows(snapshot: JsonObject) = buildList {
    for (entry in snapshot.rows("services")) {
        val binding = when (entry.value("binding")) {
            "bound" -> "已连接"
            "binding" -> "连接中"
            "unbound" -> if (entry.value("reason") != null) "连接失败" else "已发现，按需连接"
            else -> "连接状态未知"
        }
        val health = when (entry.value("health")) {
            "ready" -> "就绪"
            "busy" -> "繁忙"
            "not_ready" -> "未就绪"
            "failed" -> "故障"
            "unknown" -> "结果未知"
            else -> "尚未检查"
        }
        val checked = entry.value("healthCheckedAt")?.let { "（${localTime(it)}）" }.orEmpty()
        val capabilities = entry.rows("capabilities")
        val details = buildList {
            add("$binding    ·    健康状态  $health$checked")
            entry.value("reason")?.let { add(it) }
            add("${capabilities.size} 项能力")
            for (group in capabilities.chunked(3)) {
                add(group.joinToString("     ·     ") { "${it.value("id")} ${it.value("version")}" })
            }
            for (capability in capabilities) {
                capability.value("reason")?.let { add("${capability.value("id")} 未接入（$it）") }
            }
        }
        add(Row("${entry.value("serviceId")}   ${entry.value("version").orEmpty()}", details.joinToString(System.lineSeparator()),
            entry.value("reason") != null || health == "故障" || capabilities.any { "reason" in it }, "service:${entry.value("serviceId")}"))
    }
    for (issue in snapshot.rows("issues")) {
        val code = issue.value("code")
        val label = issue.value("serviceId") ?: issue.value("packageName")
        val reason = issue.value("reason")?.takeUnless { code == "RESERVED_SERVICE_ID" || it == "not enabled" || it == "the Service ID is occupied" }
        val details = listOfNotNull(issue.value("packageName")?.takeUnless { it == label }, issue.value("capabilityId"),
            issueTitles[code] ?: code, reason).joinToString(" · ")
        val key = listOf("packageName", "serviceId", "capabilityId", "code").joinToString(":") { issue.value(it).orEmpty() }
        add(Row("未接入  $label", details, true, "issue:$key"))
    }
    omitted(snapshot, "services", "服务")
    omitted(snapshot, "issues", "接入问题")
    if (isEmpty()) add(Row(if (snapshot.flag("catalogReady") == true) "目录中暂无 Service" else "正在扫描 Service"))
}

/** [caller] turns the ID of a caller into what the user knows it by. */
internal fun activityRows(snapshot: JsonObject, caller: (String) -> String = { it }) = buildList {
    for (call in snapshot.rows("calls")) {
        val phase = if (call.value("phase") == "pending") "等待派发" else "执行中"
        val elapsed = duration(call.number("elapsedMillis") ?: 0)
        add(Row("$phase    ${call.value("serviceId")} / ${call.value("capabilityId")}", "${call.value("callerId")?.let(caller)} · $elapsed",
            key = "call:${call.value("invocationId")}"))
    }
    omitted(snapshot, "calls", "调用")
    if (isEmpty()) add(Row("当前无调用"))
    val ui = snapshot["systemUi"] as? JsonObject
    if (ui == null) add(Row("system.ui    状态未知", key = "system.ui")) else {
        val holds = ui.rows("holds")
        val pending = ui.rows("awaitingReports").mapNotNull { it.value("serviceId") }
        for (hold in holds) {
            val title = if (hold.flag("confirmed") == true) "已占用" else "占用待核对"
            add(Row("system.ui    $title", listOfNotNull(hold.value("serviceId"), hold.value("callerId")?.let(caller)).joinToString(" · "),
                key = "hold:${hold.value("serviceId")}:${hold.value("callerId")}"))
        }
        if (ui.flag("recovering") == true || pending.isNotEmpty()) {
            add(Row("system.ui    正在核对占用", pending.joinToString(" · "), key = "system.ui"))
        } else if (holds.isEmpty() && "holdsOmitted" !in ui) add(Row("system.ui    空闲", key = "system.ui"))
        omitted(ui, "holds", "占用记录")
        omitted(ui, "awaitingReports", "待核对服务")
    }
    val guests = snapshot.rows("guests")
    if (guests.isEmpty()) add(Row("虚拟机    无连接"))
    for (guest in guests) add(Row("虚拟机    ${guest.value("id")}    ${guest.number("streams")} 路连接", key = "guest:${guest.value("id")}"))
    omitted(snapshot, "guests", "虚拟机连接")
}

private val eventTitles = mapOf(
    "internal_error" to "Runtime 内部错误", "disconnected" to "连接断开", "binding_lost" to "Service 连接中断",
    "guest_stream_failed" to "虚拟机通道故障", "guest_refused" to "虚拟机连接被拒绝", "contract_conflict" to "服务契约冲突",
    "call_refused" to "调用被拒绝", "cancel_not_delivered" to "取消发送失败", "hold_state_missing" to "占用状态缺失",
    "hold_acquired" to "取得占用", "hold_released" to "释放占用", "hold_check_finished" to "占用核对结束",
    "agent_requested" to "智能体申请接入", "agent_allowed" to "已允许智能体接入", "agent_denied" to "已拒绝智能体接入",
    "agent_removed" to "已移出受信名单", "agent_changed" to "已修改智能体的服务", "agent_revoked" to "已撤销智能体接入", "agent_restored" to "已恢复智能体接入",
)
private val routineEvents = setOf(
    "hold_acquired", "hold_released", "hold_check_finished", "disconnected",
    "agent_requested", "agent_allowed", "agent_denied", "agent_changed", "agent_revoked", "agent_restored", "agent_removed",
)

internal fun eventRows(snapshot: JsonObject, caller: (String) -> String = { it }) = buildList {
    for (event in snapshot.rows("events")) {
        val fields = event["fields"] as? JsonObject
        val kind = event.value("kind")
        val code = fields?.value("code")
        val title = when {
            code == "DEADLINE_EXCEEDED" -> "调用超时"
            kind == "call_settled" -> "调用错误"
            else -> eventTitles[kind] ?: kind ?: "诊断事件"
        }
        val detail = listOfNotNull(code, fields?.value("service"), fields?.value("capability"), fields?.value("caller")?.let(caller),
            fields?.value("reason"), fields?.value("where"), fields?.value("suspended")).joinToString(" · ")
        add(Row("$title     ${event.value("time")?.let(::localTime).orEmpty()}", detail,
            kind !in routineEvents, "event:${event.value("time")}:$kind:$fields"))
    }
    omitted(snapshot, "events", "事件")
    if (isEmpty()) add(Row("暂无诊断事件"))
}
