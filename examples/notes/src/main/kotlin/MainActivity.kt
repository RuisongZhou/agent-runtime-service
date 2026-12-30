package com.example.notes

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.Welcome
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 记事本界面。读写都经 Runtime 调用本应用的 [NoteService]，和 Agent 走同一条路。 */
class MainActivity : Activity() {
    private lateinit var client: RuntimeClient
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var notes: TextView
    private lateinit var retry: Button

    /** 当前列表用的搜索词，null 表示全部。 */
    private var query: String? = null

    private val listener = object : RuntimeClient.Listener {
        override fun onConnected(welcome: Welcome) = ui { retry.visibility = View.GONE; refresh() }
        override fun onAccessPending() = ui { status.text = "请打开「Runtime 管理」，允许本应用使用记事" }
        override fun onRefused(error: Exception) = ui {
            status.text = "无法使用 Runtime：${error.message}"
            retry.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        input = EditText(this).apply { hint = "写点什么，例如：买牛奶" }
        status = TextView(this).apply { text = "正在连接 Runtime…" }
        notes = TextView(this).apply { textSize = 18f }
        retry = button("重新申请") { client.requestAccess() }.apply { visibility = View.GONE }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            val space = (16 * resources.displayMetrics.density).toInt()
            setPadding(space, space, space, space)
            addView(input)
            addView(button("保存") { save() })
            // 输入框为空时列出全部
            addView(button("搜索") { query = input.text.toString().trim().take(100).ifEmpty { null }; refresh() })
            addView(retry)
            addView(status)
            addView(ScrollView(this@MainActivity).apply { addView(notes) })
        })
        client = RuntimeClient(this, "记事本", listener)
    }

    /** Agent 可能刚记了新内容，回到界面时重新读取。 */
    override fun onResume() {
        super.onResume()
        if (client.whenConnected().let { it.isDone && !it.isCompletedExceptionally }) refresh()
    }

    override fun onDestroy() {
        client.close()
        super.onDestroy()
    }

    private fun save() {
        val text = input.text.toString().trim()
        if (text.isEmpty() || text.length > 500) {
            status.text = "请输入 1 到 500 个字"
            return
        }
        // 先存下幂等键再调用。同一段内容重试时沿用它，避免存成两条。
        val pending = getPreferences(MODE_PRIVATE)
        val key = pending.getString("key", null).takeIf { pending.getString("text", null) == text }
            ?: UUID.randomUUID().toString()
        pending.edit().putString("text", text).putString("key", key).apply()
        status.text = "正在保存…"
        client.call(SERVICE, "add", "1.0", buildJsonObject { put("text", text) }, idempotencyKey = key)
            .result.thenAccept { reply ->
                ui {
                    if (reply.status != CallStatus.OK) {
                        status.text = problemOf(reply)
                    } else {
                        pending.edit().clear().apply()
                        input.text.clear()
                        query = null
                        refresh()
                    }
                }
            }
    }

    private fun refresh() {
        val wanted = query
        val payload = buildJsonObject {
            wanted?.let { put("query", it) }
            put("limit", 20)
        }
        client.call(SERVICE, "search", "1.0", payload).result.thenAccept { reply ->
            ui {
                // 较早的搜索晚到时丢弃
                if (wanted != query) return@ui
                val found = noteTexts(reply)
                if (found == null) {
                    status.text = problemOf(reply)
                } else {
                    status.text = if (wanted == null) "最近的记事" else "包含“$wanted”的记事"
                    notes.text = if (found.isEmpty()) "没有记事" else found.joinToString("\n\n")
                }
            }
        }
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
    }

    /** SDK 的回调不在主线程上。 */
    private fun ui(action: () -> Unit) = runOnUiThread { if (!isDestroyed) action() }

    private companion object {
        const val SERVICE = "com.example.notes"
    }
}
