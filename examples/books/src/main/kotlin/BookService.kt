package com.example.books

import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.service.CapabilityCall
import com.kylinos.ai.capability.service.CapabilityService
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class BookService : CapabilityService() {
    override fun onInvoke(call: CapabilityCall) {
        if (call.isCancelled) return call.fail(ErrorCodes.CANCELLED, "已取消", Execution.NOT_STARTED)
        if (Instant.now() >= call.deadline) {
            return call.fail(ErrorCodes.DEADLINE_EXCEEDED, "查询已超时", Execution.NOT_STARTED)
        }

        // SDK 已按 lookup.json 验证必填字段和类型。
        val bookId = call.payload.jsonObject.getValue("bookId").jsonPrimitive.content
        call.complete(buildJsonObject { put("title", titleOf(bookId)) })
    }
}
