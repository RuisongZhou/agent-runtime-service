package dev.moss.runtime.console

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.moss.runtime.api.IAgentAccess

/**
 * Asks the user about one agent. While it is open, the list may change: the dialog keeps what the user
 * selected, and it can no longer be confirmed once its request or agent is gone.
 */
internal class DecisionDialog(
    private val page: ConsoleActivity,
    private val connection: AccessConnection,
    decision: Decision,
    private var access: AgentAccess,
    private val closed: () -> Unit,
) {
    var decision = decision
        private set

    /** Null while the Runtime cannot be reached. */
    private var current: AgentAccess? = access
    private val label = access.label(decision.id)
    private val choices = LinearLayout(page).apply { orientation = LinearLayout.VERTICAL }
    private val problem = page.label("", 16, ConsoleActivity.AMBER).apply { visibility = View.GONE }
    private var shown = emptyList<ServiceChoice>()
    private var busy = false

    /** The outcome is final and stays on the screen until the user closes the dialog. */
    private var settled = false
    private val dialog: AlertDialog
    private val confirm: Button
    private val deny: Button?

    init {
        val body = LinearLayout(page).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(page.dp(24), page.dp(12), page.dp(24), page.dp(4))
        }
        if (decision.kind == Decision.Kind.ALLOW) {
            body.addView(page.label("配对码  ${readableCode(decision.code)}", 24, ConsoleActivity.GREEN, true).apply { setPadding(0, 0, 0, page.dp(8)) })
        }
        body.addView(page.label(explanation(), 16, ConsoleActivity.MUTED).apply { setLineSpacing(page.dp(5).toFloat(), 1f) })
        if (decision.kind != Decision.Kind.REVOKE) {
            body.addView(page.label("可以使用的服务", 17, ConsoleActivity.INK, true), page.spaced())
            body.addView(choices)
        }
        body.addView(problem, page.spaced())
        val title = when (decision.kind) {
            Decision.Kind.ALLOW -> "允许「$label」接入？"
            Decision.Kind.CHANGE -> "修改「$label」可以使用的服务"
            Decision.Kind.REVOKE -> "撤销「$label」的接入？"
        }
        dialog = AlertDialog.Builder(page).setTitle(title).setView(ScrollView(page).apply { addView(body) })
            .setPositiveButton(CONFIRM.getValue(decision.kind), null)
            .setNegativeButton("取消", null)
            .apply { if (decision.kind == Decision.Kind.ALLOW) setNeutralButton("拒绝", null) }
            .setOnDismissListener { closed() }
            .show()
        // A click next to the dialog must not discard the selection.
        dialog.setCanceledOnTouchOutside(false)
        // Set afterwards, because the listeners of the builder close the dialog whatever the outcome is.
        confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.setOnClickListener { confirm() }
        deny = dialog.getButton(AlertDialog.BUTTON_NEUTRAL).takeIf { decision.kind == Decision.Kind.ALLOW }
        deny?.setOnClickListener { this.decision.let { d -> send { it.deny(d.id, d.code) } } }
        update(access)
    }

    private fun explanation(): String = when (decision.kind) {
        Decision.Kind.ALLOW -> listOf(
            "请先确认配对码与智能体里显示的一致，不一致就不要允许。",
            "自报名称  $label",
            "来源应用  ${access.requests.find { it.id == decision.id }?.let { page.sourceApp(it.uid, detailed = true) } ?: "未知"}",
            "名称由对方填写，来源应用由系统识别，都仅供参考。",
        ).joinToString("\n")
        Decision.Kind.CHANGE -> "取消勾选的服务会立即停止提供。"
        Decision.Kind.REVOKE -> "它会立即失去所有服务，正在执行的调用可以完成。以后要重新接入，需要再次申请并核对配对码。"
    }

    /** [next] is null while the Runtime cannot be reached. */
    fun update(next: AgentAccess?) {
        current = next
        if (next != null) access = next
        // A Service the agent already has stays in the list, or saving would silently drop it.
        val held = access.agents.find { it.id == decision.id }?.services.orEmpty()
        val missing = held.filter { id -> access.services.none { it.id == id } }.map { ServiceChoice(it, access.serviceName(it), null) }
        if (decision.kind != Decision.Kind.REVOKE && access.services + missing != shown) list(access.services + missing)
        enable()
        if (next?.accepts(decision) == false && !busy && !settled) tell(PROBLEMS.getValue("gone"))
    }

    private fun enable() {
        confirm.isEnabled = !busy && !settled && decision.isReady(current)
        deny?.isEnabled = !busy && current?.accepts(decision) == true
    }

    private fun list(services: List<ServiceChoice>) {
        shown = services
        decision = decision.copy(selected = decision.selected.intersect(services.map { it.id }.toSet()))
        choices.removeAllViews()
        if (services.isEmpty()) choices.addView(page.label("还没有安装任何服务。", 16, ConsoleActivity.MUTED), page.spaced())
        for (service in services) choices.addView(CheckBox(page).apply {
            text = SpannableStringBuilder(service.name).apply {
                val start = length
                append("\n").append(service.description ?: service.id)
                setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(ConsoleActivity.MUTED), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            textSize = 17f
            typeface = Typeface.DEFAULT
            setTextColor(ConsoleActivity.INK)
            setPadding(page.dp(8), page.dp(8), 0, page.dp(8))
            isChecked = service.id in decision.selected
            setOnCheckedChangeListener { _, on ->
                decision = decision.toggle(service.id, on)
                enable()
            }
        })
    }

    private fun confirm() {
        val decision = decision
        val services = decision.selected.toTypedArray()
        when (decision.kind) {
            Decision.Kind.ALLOW -> send { it.allow(decision.id, decision.code, services) }
            Decision.Kind.CHANGE -> send { it.change(decision.id, services) }
            Decision.Kind.REVOKE -> send { it.revoke(decision.id) }
        }
    }

    private fun send(action: (IAgentAccess) -> String) {
        busy = true
        enable()
        connection.decide(action) { outcome ->
            busy = false
            enable()
            when {
                outcome == "done" -> dismiss()
                outcome == "failed" && decision.kind == Decision.Kind.REVOKE -> {
                    settled = true
                    enable()
                    tell("已经停止接入，但还没有写入存储。Runtime 会自动重试保存，在此之前请不要重启设备。")
                }
                else -> tell(PROBLEMS[outcome] ?: "Runtime 没有保存成功，请重试。")
            }
        }
    }

    private fun tell(message: String) {
        problem.text = message
        problem.visibility = View.VISIBLE
    }

    fun dismiss() = dialog.dismiss()

    private companion object {
        val PROBLEMS = mapOf(
            "gone" to "这项申请或授权已经失效。请关闭后查看最新状态。",
            "invalid" to "所选服务已经变化，请重新选择。",
            "lost" to "与 Runtime 的连接中断。请核对当前状态后再操作。",
        )
        val CONFIRM = mapOf(Decision.Kind.ALLOW to "允许", Decision.Kind.CHANGE to "保存", Decision.Kind.REVOKE to "撤销接入")
    }
}
