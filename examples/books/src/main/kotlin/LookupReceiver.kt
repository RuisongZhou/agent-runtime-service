package com.example.books

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.client.ConnectionRefusedException
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.RuntimeResponse
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class LookupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val bookId = intent.getStringExtra("bookId") ?: "B01"
        val app = context.applicationContext
        val ordered = isOrderedBroadcast
        // 在后台限时等待，把结果交还给发起广播的 adb 命令。
        val pending = goAsync()
        thread(name = "book-lookup") {
            try {
                val message = lookup(app, bookId)
                if (ordered) pending.resultData = message
            } finally {
                pending.finish()
            }
        }
    }

    private fun lookup(app: Context, bookId: String): String {
        if (bookId.length !in 1..16) return "编号长度应为 1 到 16 个字符"
        val awaitingAccess = AtomicBoolean(false)
        val listener = object : RuntimeClient.Listener {
            override fun onAccessPending() = awaitingAccess.set(true)
        }
        return try {
            RuntimeClient(app, "示例读者", listener).use { client ->
                client.whenConnected().get(2, SECONDS)
                val call = client.call(
                    serviceId = "com.example.books",
                    capabilityId = "book.lookup",
                    version = "1.0",
                    payload = buildJsonObject { put("bookId", bookId) },
                    timeout = Duration.ofSeconds(2),
                )
                formatReply(call.result.get(4, SECONDS))
            }
        } catch (error: ExecutionException) {
            when (error.cause) {
                is ConnectionRefusedException, is SecurityException -> "应用未获授权，请检查 Runtime 管理"
                else -> "Runtime 未安装或无法连接"
            }
        } catch (_: TimeoutException) {
            if (awaitingAccess.get()) "请在 Runtime 管理中允许应用后重新查询" else "查询超时"
        } catch (_: SecurityException) {
            "没有连接权限"
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "查询已中断"
        }
    }
}

internal fun formatReply(reply: RuntimeResponse): String {
    if (reply.status == CallStatus.OK) {
        val data = reply.result?.get("data") as? JsonObject
        return data?.toString() ?: "响应缺少查询结果"
    }
    if (reply.status == CallStatus.UNKNOWN) return "查询结果未知，可以重新查询"
    return when (reply.error?.code) {
        ErrorCodes.PERMISSION_DENIED -> "应用没有使用书架的权限"
        ErrorCodes.CAPABILITY_UNAVAILABLE, ErrorCodes.SERVICE_UNAVAILABLE -> "未找到可用的书架，请检查安装和授权"
        else -> "查询失败：${reply.error?.code}"
    }
}
