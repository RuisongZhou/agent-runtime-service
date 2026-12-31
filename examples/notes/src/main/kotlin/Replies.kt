package com.example.notes

import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.RuntimeResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 搜索结果里的正文。调用没有成功时返回 null，不能当作“没有记事”。 */
internal fun noteTexts(reply: RuntimeResponse): List<String>? {
    if (reply.status != CallStatus.OK) return null
    val data = reply.result?.get("data") as? JsonObject
    val items = data?.get("items") as? JsonArray ?: return null
    return items.map { it.jsonObject.getValue("text").jsonPrimitive.content }
}

internal fun problemOf(reply: RuntimeResponse): String {
    if (reply.status == CallStatus.UNKNOWN) return "结果未知，可以再试一次"
    return when (reply.error?.code) {
        ErrorCodes.PERMISSION_DENIED, ErrorCodes.ACCESS_PENDING -> "请在「Runtime 管理」里允许本应用使用记事"
        ErrorCodes.CAPABILITY_UNAVAILABLE, ErrorCodes.SERVICE_UNAVAILABLE -> "记事服务不可用，请在「Runtime 管理」里检查是否已启用"
        else -> "操作失败：${reply.error?.code}"
    }
}
