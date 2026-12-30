package com.example.notes

import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.service.CapabilityCall
import com.kylinos.ai.capability.service.CapabilityService
import java.time.Instant
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class NoteService : CapabilityService() {
    override fun onInvoke(call: CapabilityCall) {
        // 调用可能排过队，先确认还需要执行
        if (call.isCancelled) return call.fail(ErrorCodes.CANCELLED, "已取消", Execution.NOT_STARTED)
        if (Instant.now() >= call.deadline) {
            return call.fail(ErrorCodes.DEADLINE_EXCEEDED, "排队超时，没有执行", Execution.NOT_STARTED)
        }
        when (call.capability.id) {
            "search" -> search(call)
            "add" -> add(call)
        }
    }

    // SDK 已按 Schema 检查过参数，也确认了 safe 能力带有幂等键。
    private fun search(call: CapabilityCall) {
        val input = call.payload.jsonObject
        val limit = input["limit"]?.jsonPrimitive?.int ?: 10
        val found = NoteStore.of(this).search(input["query"]?.jsonPrimitive?.content, limit)
        call.complete(buildJsonObject {
            putJsonArray("items") {
                found.forEach { addJsonObject { put("noteId", it.id); put("text", it.text) } }
            }
        })
    }

    private fun add(call: CapabilityCall) {
        val text = call.payload.jsonObject.getValue("text").jsonPrimitive.content
        val id = NoteStore.of(this).add(call.callerId, call.idempotencyKey!!, text)
            ?: return call.fail(ErrorCodes.IDEMPOTENCY_CONFLICT, "这个键已用于另一段内容，请换一个", Execution.NOT_STARTED)
        call.complete(buildJsonObject { put("noteId", id) })
    }
}
