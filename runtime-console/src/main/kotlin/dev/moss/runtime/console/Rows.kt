package dev.moss.runtime.console

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

internal data class Row(val title: String, val detail: String = "", val warning: Boolean = false)
internal fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.content
internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private fun localTime(value: String) = runCatching { clock.format(Instant.parse(value)) }.getOrDefault(value)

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
    snapshot.number("${key}Omitted")?.let { add(Row("另有 $it 项$label 超出快照容量", warning = true)) }
}

private val issueTitles = mapOf(
    "UNTRUSTED" to "签名不受信任", "PERMISSION_MISMATCH" to "绑定权限不符", "INVALID_DESCRIPTOR" to "描述文件无效",
    "UNSUPPORTED_SPI" to "接口版本不兼容", "DUPLICATE_SERVICE_ID" to "服务标识重复", "UNKNOWN_RESOURCE" to "资源未注册",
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
            entry.value("reason") != null || health == "故障" || capabilities.any { "reason" in it }))
    }
    for (issue in snapshot.rows("issues")) {
        val code = issue.value("code")
        val label = issue.value("serviceId") ?: issue.value("packageName")
        val details = listOfNotNull(issue.value("packageName")?.takeUnless { it == label }, issue.value("capabilityId"),
            issueTitles[code] ?: code, issue.value("reason")).joinToString(" · ")
        add(Row("未接入  $label", details, true))
    }
    omitted(snapshot, "services", "服务")
    omitted(snapshot, "issues", "接入问题")
    if (isEmpty()) add(Row(if (snapshot.flag("catalogReady") == true) "目录中暂无 Service" else "正在扫描 Service"))
}

internal fun activityRows(snapshot: JsonObject) = buildList {
    for (call in snapshot.rows("calls")) {
        val phase = if (call.value("phase") == "pending") "等待派发" else "执行中"
        val elapsed = duration(call.number("elapsedMillis") ?: 0)
        add(Row("$phase    ${call.value("serviceId")} / ${call.value("capabilityId")}", "${call.value("callerId")} · $elapsed"))
    }
    omitted(snapshot, "calls", "调用")
    if (isEmpty()) add(Row("当前无调用"))
    val ui = snapshot["systemUi"] as? JsonObject
    if (ui == null) add(Row("system.ui    状态未知")) else {
        val holds = ui.rows("holds")
        val pending = ui.rows("awaitingReports").mapNotNull { it.value("serviceId") }
        for (hold in holds) {
            val title = if (hold.flag("confirmed") == true) "已占用" else "占用待核对"
            add(Row("system.ui    $title", listOfNotNull(hold.value("serviceId"), hold.value("callerId")).joinToString(" · ")))
        }
        if (ui.flag("recovering") == true || pending.isNotEmpty()) {
            add(Row("system.ui    正在核对占用", pending.joinToString(" · ")))
        } else if (holds.isEmpty() && "holdsOmitted" !in ui) add(Row("system.ui    空闲"))
        omitted(ui, "holds", "占用记录")
        omitted(ui, "awaitingReports", "待核对服务")
    }
    val guests = snapshot.rows("guests")
    if (guests.isEmpty()) add(Row("虚拟机    无连接"))
    for (guest in guests) add(Row("虚拟机    ${guest.value("id")}    ${guest.number("streams")} 路连接"))
    omitted(snapshot, "guests", "虚拟机连接")
}

private val eventTitles = mapOf(
    "internal_error" to "Runtime 内部错误", "disconnected" to "连接断开", "binding_lost" to "Service 连接中断",
    "guest_stream_failed" to "虚拟机通道故障", "guest_refused" to "虚拟机连接被拒绝", "contract_conflict" to "服务契约冲突",
    "call_refused" to "调用被拒绝", "cancel_not_delivered" to "取消发送失败", "hold_state_missing" to "占用状态缺失",
    "hold_acquired" to "取得占用", "hold_released" to "释放占用", "hold_check_finished" to "占用核对结束",
)

internal fun eventRows(snapshot: JsonObject) = buildList {
    for (event in snapshot.rows("events")) {
        val fields = event["fields"] as? JsonObject
        val kind = event.value("kind")
        val code = fields?.value("code")
        val title = when {
            code == "DEADLINE_EXCEEDED" -> "调用超时"
            kind == "call_settled" -> "调用错误"
            else -> eventTitles[kind] ?: kind ?: "诊断事件"
        }
        val detail = listOfNotNull(code, fields?.value("service"), fields?.value("capability"), fields?.value("caller"),
            fields?.value("reason"), fields?.value("where"), fields?.value("suspended")).joinToString(" · ")
        add(Row("$title     ${event.value("time")?.let(::localTime).orEmpty()}", detail,
            kind !in setOf("hold_acquired", "hold_released", "hold_check_finished", "disconnected")))
    }
    omitted(snapshot, "events", "事件")
    if (isEmpty()) add(Row("暂无诊断事件"))
}
