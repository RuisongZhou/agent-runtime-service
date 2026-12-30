package com.kylinos.ai.capability.console

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int

internal data class DeclaredService(
    val id: String,
    val name: String,
    val description: String?,
    val capabilities: List<String>,
    val occupied: Boolean,
) {
    val title get() = if (occupied) "$name（标识已被占用，$id）" else name
}

internal data class ServiceApp(
    val app: AppChoice,
    val state: State,
    val automatic: Boolean,
    val services: List<DeclaredService>,
    val replaced: Boolean = false,
) {
    enum class State(val title: String) {
        PENDING("待允许"), ENABLED("已启用"), DISABLED("已停用"), MISSING("已卸载"),
    }

    val actions get() = when (state) {
        State.PENDING -> listOf(Decision.Kind.SERVICE_ALLOW)
        State.ENABLED -> listOf(Decision.Kind.SERVICE_DISABLE, Decision.Kind.SERVICE_REMOVE)
        State.DISABLED -> listOf(Decision.Kind.SERVICE_ENABLE, Decision.Kind.SERVICE_REMOVE)
        State.MISSING -> listOf(Decision.Kind.SERVICE_REMOVE)
    }

    fun row(): Row {
        val status = when {
            state == State.MISSING && replaced -> "原签名已失效"
            state == State.ENABLED && services.all { it.occupied } -> "已允许"
            state == State.ENABLED && automatic -> "自动启用"
            else -> state.title
        }
        val detail = buildList {
            if (app.packageName != app.label) add(app.packageName)
            if (state == State.MISSING) {
                add("签名证书 SHA-256  ${app.fingerprint}")
                add(if (replaced) "签名已变化，原来的勾选已清除。允许新签名后将替换这条记录。" else "记录已保留。用原签名装回后恢复原状态。")
            }
            services.filter { it.title != app.label || services.size > 1 }.forEach { add(it.title) }
        }
        return Row("$status    ${app.label}", detail.joinToString("\n"),
            state == State.PENDING || services.any { it.occupied }, "serviceApp:${app.packageName}:${app.certificate}:$state")
    }
}

internal fun serviceWarning(error: String?) = when (error) {
    null -> null
    "full" -> "服务记录已达上限。请先移除不再使用的记录。"
    "corrupt" -> "无法读取服务记录。自动启用已暂停，请逐个核对应用和签名后重新允许。"
    else -> "服务记录保存失败。请检查存储空间，核对当前状态后重试。"
}

internal fun Decision.serviceExplanation(provider: ServiceApp?): String = buildList {
    val identity = requireNotNull(app)
    add("名称  ${identity.label}\n包名  ${identity.packageName}")
    add("签名证书 SHA-256\n${identity.fingerprint}")
    when (kind) {
        Decision.Kind.SERVICE_ALLOW, Decision.Kind.SERVICE_ENABLE -> {
            add("请核对包名和签名。名称和说明由开发者自行填写。")
            add("允许后，这个应用内的所有服务都能接入。每项服务都能看到智能体发给它的内容。应用用相同签名更新后，新增的能力会直接可用。")
            if (kind == Decision.Kind.SERVICE_ENABLE) add("之前勾选的智能体可以继续使用这些服务。")
            if (provider?.services.orEmpty().any { it.occupied }) add("标识已被占用的服务暂时无法使用，原来的服务不受影响。")
        }
        Decision.Kind.SERVICE_DISABLE -> add("这个应用的所有服务将立即停止接收新调用，订阅会停止，未发出的请求会取消。已经发出的调用可以完成。重新启用后，原来的智能体勾选仍然有效。")
        Decision.Kind.SERVICE_REMOVE -> {
            add("将清除这个应用的允许记录和所有智能体对它的勾选。其他应用以后可以接替这些服务，智能体需要重新勾选。")
            if (provider?.automatic == true) add("这个应用符合自动启用条件，移除记录后仍会自动启用。")
        }
        else -> error("Not a service decision")
    }
    provider?.services?.forEach { service ->
        add(buildList {
            add(service.title)
            service.description?.let(::add)
            add("能力  " + service.capabilities.joinToString("、").ifEmpty { "未列出" })
        }.joinToString("\n"))
    }
}.joinToString("\n\n")

internal fun JsonObject.requiredText(key: String): String = (getValue(key) as JsonPrimitive).run {
    require(isString && content.isNotBlank())
    content
}

internal fun String.displayText() = filterNot {
    it.isISOControl() || it.category == CharCategory.FORMAT || it.category == CharCategory.LINE_SEPARATOR || it.category == CharCategory.PARAGRAPH_SEPARATOR
}

internal fun JsonObject.serviceApp(): ServiceApp {
    val packageName = requiredText("packageName")
    val uid = (getValue("uid") as JsonPrimitive).int
    val state = ServiceApp.State.valueOf(requiredText("state").uppercase())
    require(if (state == ServiceApp.State.MISSING) uid == -1 else uid >= 0)
    val identity = AppChoice(packageName, uid, requiredText("certificate"), value("name")?.displayText().orEmpty().ifBlank { packageName })
    val services = (getValue("services") as JsonArray).map { item ->
        val service = item as JsonObject
        DeclaredService(
            service.requiredText("id"), service.value("name")?.displayText().orEmpty().ifBlank { "未命名服务" }, service.value("description")?.displayText(),
            (service.getValue("capabilities") as JsonArray).map { (it as JsonPrimitive).content.displayText().ifBlank { "未命名能力" } },
            service.value("occupied")!!.toBooleanStrict(),
        )
    }
    return ServiceApp(identity, state, value("automatic")!!.toBooleanStrict(), services, value("replaced") == "true")
}
