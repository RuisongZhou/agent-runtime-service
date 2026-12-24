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
import dev.moss.runtime.api.IAgentAccess

/**
 * Asks the user about one agent. While it is open, the list may change: the dialog keeps what the user
 * selected, and it can no longer be confirmed once its request or agent is gone.
 */
internal class DecisionDialog(
    private val page: ConsoleActivity,
    private val connection: AccessConnection,
    val open: OpenDecision,
    private var access: AgentAccess,
    private val closed: () -> Unit,
) {
    private val kind = open.decision.kind

    /** Null while the Runtime cannot be reached, so that nothing can be decided. */
    private var current: AgentAccess? = null
    private val label = access.label(open.decision.id)
    private val choices = LinearLayout(page).apply { orientation = LinearLayout.VERTICAL }
    private val boxes = mutableMapOf<String, CheckBox>()
    private val none = page.label("还没有安装任何服务。", 16, ConsoleActivity.MUTED)
    private val problem = page.label("", 16, ConsoleActivity.AMBER).apply {
        setPadding(page.dp(24), page.dp(8), page.dp(24), page.dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val services = KeyedChildren<ServiceChoice, CheckBox>(
        key = { it.id },
        create = { service -> CheckBox(page).also { prepare(it, service.id) } },
        update = { box, service ->
            val text = describe(service)
            if (box.text.toString() != text.toString()) box.text = text
            box.isChecked = service.id in open.decision.selected
        },
        insert = choices::addView,
        remove = { box ->
            choices.removeView(box)
            boxes.values.remove(box)
        },
    )
    private val dialog: AlertDialog
    private val confirm: Button
    private val cancel: Button
    private val deny: Button?

    /** Controls lose the focus while they are locked. */
    private var focused: View? = null

    init {
        val body = LinearLayout(page).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(page.dp(24), page.dp(12), page.dp(24), page.dp(4))
        }
        if (kind == Decision.Kind.ALLOW) {
            body.addView(page.label("配对码  ${readableCode(open.decision.code)}", 24, ConsoleActivity.GREEN, true).apply { setPadding(0, 0, 0, page.dp(8)) })
        }
        body.addView(page.label(explanation(), 16, ConsoleActivity.MUTED).apply { setLineSpacing(page.dp(5).toFloat(), 1f) })
        if (kind != Decision.Kind.REVOKE) {
            body.addView(page.label("可以使用的服务", 17, ConsoleActivity.INK, true), page.spaced())
            body.addView(none, page.spaced())
            body.addView(choices)
        }
        // Below what scrolls, so that a long list cannot hide it. The list gives way when there is little room.
        val content = LinearLayout(page).apply {
            orientation = LinearLayout.VERTICAL
            val width = LinearLayout.LayoutParams.MATCH_PARENT
            val height = LinearLayout.LayoutParams.WRAP_CONTENT
            addView(SteadyScrollView(page).apply { addView(body) }, LinearLayout.LayoutParams(width, height, 1f))
            addView(problem, LinearLayout.LayoutParams(width, height))
        }
        val title = when (kind) {
            Decision.Kind.ALLOW -> "允许「$label」接入？"
            Decision.Kind.CHANGE -> "修改「$label」可以使用的服务"
            Decision.Kind.REVOKE -> "撤销「$label」的接入？"
        }
        dialog = AlertDialog.Builder(page).setTitle(title).setView(content)
            .setPositiveButton(CONFIRM.getValue(kind), null)
            .setNegativeButton("取消", null)
            .apply { if (kind == Decision.Kind.ALLOW) setNeutralButton("拒绝", null) }
            .setOnDismissListener { closed() }
            .show()
        // A click next to the dialog must not discard the selection.
        dialog.setCanceledOnTouchOutside(false)
        // Set afterwards, because the listeners of the builder close the dialog whatever the outcome is.
        confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.setOnClickListener { confirm() }
        cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        deny = dialog.getButton(AlertDialog.BUTTON_NEUTRAL).takeIf { kind == Decision.Kind.ALLOW }
        deny?.setOnClickListener { open.decision.let { d -> send { it.deny(d.id, d.code) } } }
        open.changed = ::show
        update(access)
    }

    private fun explanation(): String = when (kind) {
        Decision.Kind.ALLOW -> listOf(
            "请先确认配对码与智能体里显示的一致，不一致就不要允许。",
            "自报名称  $label",
            "来源应用  ${access.requests.find { it.id == open.decision.id }?.let { page.sourceApp(it.uid, detailed = true) } ?: "未知"}",
            "名称由对方填写，来源应用由系统识别，都仅供参考。",
        ).joinToString("\n")
        Decision.Kind.CHANGE -> "取消勾选的服务会立即停止提供。"
        Decision.Kind.REVOKE -> "它会立即失去所有服务，正在执行的调用可以完成。" +
            if (access.revoked != null) "以后可以在「智能体接入」里点「恢复接入」，恢复原来勾选的服务。"
            else "当前 Runtime 需要智能体重新申请并核对配对码。"
    }

    private fun prepare(box: CheckBox, service: String) = box.run {
        boxes[service] = this
        textSize = 17f
        typeface = Typeface.DEFAULT
        setTextColor(ConsoleActivity.INK)
        setPadding(page.dp(8), page.dp(8), 0, page.dp(8))
        isChecked = service in open.decision.selected
        setOnCheckedChangeListener { _, on ->
            open.select(service, on)
            show()
        }
    }

    private fun describe(service: ServiceChoice) = SpannableStringBuilder(service.name).apply {
        val start = length
        append("\n").append(service.description ?: service.id)
        setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(ConsoleActivity.MUTED), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** [next] is null while the Runtime cannot be reached. */
    fun update(next: AgentAccess?) {
        // In a new window the last state is shown before the connection is back.
        current = next?.takeIf { connection.ready }
        if (next != null) access = next
        val offered = access.offered(open.decision)
        open.follow(next, offered)
        if (kind != Decision.Kind.REVOKE) {
            services.show(offered)
            none.visibility = if (offered.isEmpty()) View.VISIBLE else View.GONE
        }
        show()
    }

    private fun show() {
        if (open.done) return dismiss()
        // While the answer is under way, leaving would hide it.
        dialog.setCancelable(!open.sending)
        confirm.isEnabled = open.canConfirm(current)
        deny?.isEnabled = open.canDeny(current)
        cancel.isEnabled = !open.sending
        boxes.values.forEach { it.isEnabled = !open.sending }
        val message = open.problem.orEmpty()
        if (problem.text.toString() != message) problem.text = message
        problem.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        if (!open.sending) {
            focused?.takeIf { it.isAttachedToWindow && it.isEnabled }?.requestFocus()
            focused = null
        }
    }

    private fun confirm() {
        val decision = open.decision
        val services = decision.selected.toTypedArray()
        when (decision.kind) {
            Decision.Kind.ALLOW -> send { it.allow(decision.id, decision.code, services) }
            Decision.Kind.CHANGE -> send { it.change(decision.id, services) }
            Decision.Kind.REVOKE -> send { it.revoke(decision.id) }
        }
    }

    private fun send(action: (IAgentAccess) -> String) {
        focused = dialog.currentFocus
        open.send()
        show()
        // Not told to this window, which may be gone by then.
        connection.decide(action, open::answer)
    }

    fun dismiss() {
        open.changed = {}
        dialog.dismiss()
    }

    private companion object {
        val CONFIRM = mapOf(Decision.Kind.ALLOW to "允许", Decision.Kind.CHANGE to "保存", Decision.Kind.REVOKE to "撤销接入")
    }
}
