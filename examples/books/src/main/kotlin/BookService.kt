package dev.moss.example.books

import dev.moss.runtime.contract.ErrorCodes
import dev.moss.runtime.contract.Execution
import dev.moss.runtime.service.AgentCall
import dev.moss.runtime.service.AgentService
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class BookService : AgentService() {
    override fun onInvoke(call: AgentCall) {
        if (call.isCancelled) return call.fail(ErrorCodes.CANCELLED, "已取消", Execution.NOT_STARTED)
        if (Instant.now() >= call.deadline) {
            return call.fail(ErrorCodes.DEADLINE_EXCEEDED, "查询已超时", Execution.NOT_STARTED)
        }

        // SDK 已按 lookup.json 验证必填字段和类型。
        val id = call.payload.jsonObject.getValue("id").jsonPrimitive.content
        call.complete(buildJsonObject { put("title", titleOf(id)) })
    }
}
