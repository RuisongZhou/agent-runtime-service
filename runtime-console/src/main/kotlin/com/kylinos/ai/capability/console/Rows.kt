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

internal fun parseJsonObject(text: String?): JsonObject? {
    if (text == null) return null
    return runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
}

internal fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
internal fun localTime(value: String) = runCatching { clock.format(Instant.parse(value)) }.getOrDefault(value)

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
    "RUNTIME_OUTDATED" to "更新 Runtime 后可用", "SERVICE_OUTDATED" to "应用需要更新", "DUPLICATE_SERVICE_ID" to "标识已被占用",
    "CONTRACT_CONFLICT" to "实际能力与声明不符",
)

/** Longer than most jobs take. Services report the end of their work, and this is what a missing report looks like. */
private const val LONG_WORK_MILLIS = 30 * 60_000L
private const val MANY_PROCESS_ENDS = 3L

private fun activityOf(entry: JsonObject) = listOfNotNull(
    entry.value("lastUsedAt")?.let { "最近使用  ${localTime(it)}" },
    // While it is connected, the process is there.
    if (entry.value("binding") != "unbound") null else when (entry.value("process")) {
        "running" -> "进程仍在"
        "ended" -> "进程已退出"
        else -> null
    },
).joinToString("    ·    ")

private fun workOf(entry: JsonObject): String? {
    val count = entry.number("activeWork")?.takeIf { it > 0 } ?: return null
    val checked = entry.value("activeWorkCheckedAt")?.let { "（${localTime(it)} 查询）" }.orEmpty()
    // The first answer does not tell how long the work has been going on.
    val time = entry.number("activeWorkMillis")?.takeIf { it >= 1000 }?.let { "，至少持续了 ${duration(it)}" }.orEmpty()
    return "未做完的工作  $count 项$time$checked"
}

private fun hintsOf(entry: JsonObject) = listOfNotNull(
    "有工作长时间没有结束。如果实际已经做完，请检查这个 Service 是否漏报了任务或会话的结束"
        .takeIf { (entry.number("activeWork") ?: 0) > 0 && (entry.number("activeWorkMillis") ?: 0) >= LONG_WORK_MILLIS },
    entry.number("processEnds")?.let { "最近 1 小时内，进程在使用中退出 $it 次" + if (it >= MANY_PROCESS_ENDS) "，请检查应用是否反复崩溃" else "" },
)

internal fun catalogRows(snapshot: JsonObject) = buildList {
    for (entry in snapshot.rows("services")) {
        val binding = when (entry.value("binding")) {
            "bound" -> "已连接"
            "binding" -> "连接中"
            "unbound" -> when {
                entry.value("reason") != null -> "连接失败"
                entry.value("lastUsedAt") != null -> "已断开，按需连接"
                else -> "已发现，按需连接"
            }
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
            activityOf(entry).takeIf { it.isNotEmpty() }?.let { add(it) }
            workOf(entry)?.let { add(it) }
            addAll(hintsOf(entry))
            add("${capabilities.size} 项能力")
            for (group in capabilities.chunked(3)) {
                add(group.joinToString("     ·     ") { "${it.value("id")} ${it.value("version")}" })
            }
            for (capability in capabilities) {
                capability.value("reason")?.let { add("${capability.value("id")} 未接入（$it）") }
            }
        }
        add(Row("${entry.value("serviceId")}   ${entry.value("version").orEmpty()}", details.joinToString(System.lineSeparator()),
            entry.value("reason") != null || health == "故障" || capabilities.any { "reason" in it } ||
                (entry.number("processEnds") ?: 0) >= MANY_PROCESS_ENDS || (entry.number("activeWorkMillis") ?: 0) >= LONG_WORK_MILLIS,
            "service:${entry.value("serviceId")}"))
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

/** The state in a few rows. The pages have the details, and rows that lead to one have its name as their key. */
internal fun overviewRows(snapshot: JsonObject, access: AgentAccess?, log: List<StreamItem>) = buildList {
    val naming = Naming(snapshot, access)
    val services = snapshot.rows("services")
    val issues = snapshot.rows("issues").size + (snapshot.number("issuesOmitted") ?: 0)
    add(Row("Service", listOfNotNull(
        "${services.size + (snapshot.number("servicesOmitted") ?: 0)} 个可用", "${services.count { it.value("binding") == "bound" }} 个已连接",
        if (issues > 0) "$issues 个未接入" else null,
    ).joinToString(" · "), key = Page.SERVICES.name))
    val calls = snapshot.rows("calls").size + (snapshot.number("callsOmitted") ?: 0)
    val callers = snapshot.rows("connections").map { it.value("callerId") }.distinct().size
    add(Row("调用", "$calls 项进行中 · $callers 个调用方已连接", key = Page.CONNECTIONS.name))
    val problems = log.filter { it.level > Level.INFO }
    problems.lastOrNull()?.let {
        add(Row("日志里有 ${problems.size} 条警告或错误", "最近一条  ${it.meta}  ${it.body}", true, Page.LOG.name))
    }
    val ui = snapshot["systemUi"] as? JsonObject
    if (ui == null) add(Row("system.ui    状态未知", key = "system.ui")) else {
        val holds = ui.rows("holds")
        val pending = ui.rows("awaitingReports").mapNotNull { it.value("serviceId") }
        for (hold in holds) {
            val title = if (hold.flag("confirmed") == true) "已占用" else "占用待核对"
            add(Row("system.ui    $title", listOfNotNull(hold.value("serviceId"), naming.caller(hold.value("callerId"), null)).joinToString(" · "),
                key = "hold:${hold.value("serviceId")}:${hold.value("callerId")}"))
        }
        if (ui.flag("recovering") == true || pending.isNotEmpty()) {
            add(Row("system.ui    正在核对占用", pending.joinToString(" · "), key = "system.ui"))
        } else if (holds.isEmpty() && "holdsOmitted" !in ui) add(Row("system.ui    空闲", key = "system.ui"))
        omitted(ui, "holds", "占用记录")
        omitted(ui, "awaitingReports", "待核对服务")
    }
    val guests = snapshot.rows("guests").size + (snapshot.number("guestsOmitted") ?: 0)
    add(Row("虚拟机    ${if (guests == 0L) "无连接" else "$guests 台已连接"}", key = "guests"))
}
