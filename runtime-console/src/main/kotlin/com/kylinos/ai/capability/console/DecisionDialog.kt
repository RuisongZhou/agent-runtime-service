package com.kylinos.ai.capability.console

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
import com.kylinos.ai.capability.api.IAgentAccess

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
    private val label = open.decision.app?.label ?: access.label(open.decision.id)
    private val asked = access.appRequest(open.decision) != null
    private val choices = LinearLayout(page).apply { orientation = LinearLayout.VERTICAL }
    private val boxes = mutableMapOf<String, CheckBox>()
    private val selectsAgents = access.offersAgents(open.decision)
    private val none = page.label(if (selectsAgents) "暂无可勾选的智能体。" else "暂无可用服务。", 16, ConsoleActivity.MUTED)
    private val problem = page.label("", 16, ConsoleActivity.AMBER).apply {
        setPadding(page.dp(24), page.dp(8), page.dp(24), page.dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val options = KeyedChildren<Choice, CheckBox>(
        key = { it.id },
        create = { choice -> CheckBox(page).also { prepare(it, choice.id) } },
        update = { box, choice ->
            val text = describe(choice)
            if (box.text.toString() != text.toString()) box.text = text
            box.isChecked = choice.id in open.decision.selected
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
        if (open.decision.selectsServices || selectsAgents) {
            val heading = if (selectsAgents) "同时允许哪些智能体使用（可不选）" else "可以使用的服务"
            body.addView(page.label(heading, 17, ConsoleActivity.INK, true), page.spaced())
            if (selectsAgents) {
                body.addView(page.label("勾选后，智能体可以使用这个应用内的所有可用服务。", 16, ConsoleActivity.MUTED))
            }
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
            Decision.Kind.SERVICE_ALLOW -> "允许这个应用提供服务？"
            Decision.Kind.SERVICE_DISABLE -> "停用这个应用的所有服务？"
            Decision.Kind.SERVICE_ENABLE -> "重新启用这个应用的服务？"
            Decision.Kind.SERVICE_REMOVE -> "移除这个应用的服务记录？"
            Decision.Kind.TRUST -> if (asked) "允许「$label」使用服务？" else "添加受信应用"
            Decision.Kind.REMOVE -> "移出受信名单？"
            Decision.Kind.RESTORE -> "恢复整个应用的接入？"
            Decision.Kind.ALLOW -> "允许「$label」接入？"
            Decision.Kind.CHANGE -> "修改「$label」可以使用的服务"
            Decision.Kind.REVOKE -> "撤销「$label」的接入？"
        }
        dialog = AlertDialog.Builder(page).setTitle(title).setView(content)
            .setPositiveButton(if (asked) "允许" else kind.confirm, null)
            .setNegativeButton("取消", null)
            .apply { if (kind == Decision.Kind.ALLOW || asked) setNeutralButton("拒绝", null) }
            .setOnDismissListener { closed() }
            .show()
        // A click next to the dialog must not discard the selection.
        dialog.setCanceledOnTouchOutside(false)
        // Set afterwards, because the listeners of the builder close the dialog whatever the outcome is.
        confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.setOnClickListener { confirm() }
        cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        deny = dialog.getButton(AlertDialog.BUTTON_NEUTRAL).takeIf { kind == Decision.Kind.ALLOW || asked }
        deny?.setOnClickListener {
            if (!open.canDeny(current)) return@setOnClickListener
            val decision = open.decision
            // A decision about an app names the package, but the Runtime wants to know which request.
            val id = if (asked) current?.appRequest(decision)?.id ?: return@setOnClickListener else decision.id
            send { it.deny(id, decision.code) }
        }
        open.changed = ::show
        update(access)
    }

    private fun explanation(): String = when (kind) {
        Decision.Kind.SERVICE_ALLOW, Decision.Kind.SERVICE_DISABLE, Decision.Kind.SERVICE_ENABLE, Decision.Kind.SERVICE_REMOVE ->
            open.decision.serviceExplanation(access.provider(open.decision))
        Decision.Kind.TRUST -> requireNotNull(open.decision.app).let { app ->
            listOf(
                app.label, app.packageName, "签名证书 SHA-256", app.fingerprint,
                "受信范围是整个应用。这个应用里运行的任何程序都能免配对使用所选服务。",
                "本次选择会替换原配对授权。如有撤销记录，添加后仍需点「恢复接入」。",
                "请核对指纹。使用公开测试密钥签名的应用可被冒充，请勿添加。",
                if (asked) "应用名由开发者填写，包名和证书由系统核实。" else null,
            ).filterNotNull().joinToString("\n")
        }
        Decision.Kind.RESTORE -> requireNotNull(open.decision.app).let { app ->
            val services = access.revoked.orEmpty().find { it.id == open.decision.id }?.services.orEmpty().joinToString("、", transform = access::serviceName)
            app.packageName + "\n签名证书 SHA-256\n" + app.fingerprint + "\n该应用内的任何程序都能免配对使用以下服务。\n" + services
        }
        Decision.Kind.REMOVE -> "$label\n将断开连接，删除这项受信记录和授权。原配对授权不会恢复，之后需重新配对。"
        Decision.Kind.ALLOW -> {
            val uid = access.requests.find { it.id == open.decision.id }?.uid
            val guest = uid == GUEST_UID
            listOf(
                "请先确认配对码与${if (guest) "虚拟机" else "智能体"}里显示的一致，不一致就不要允许。",
                "自报名称  $label",
                if (uid == null) "来源应用  未知" else page.source(uid, detailed = true),
                if (guest) "名称由对方填写，仅供参考。允许后，这台虚拟机里的所有程序都能使用所选服务。" else "名称由对方填写，来源应用由系统识别，都仅供参考。",
            ).joinToString("\n")
        }
        Decision.Kind.CHANGE -> "取消勾选的服务会立即停止提供。"
        Decision.Kind.REVOKE -> "它会立即失去所有服务，正在执行的调用可以完成。" +
            if (access.revoked != null) "以后可以在「智能体接入」里点「恢复接入」，恢复原来勾选的服务。"
            else "当前 Runtime 需要智能体重新申请并核对配对码。"
    }

    private fun prepare(box: CheckBox, id: String) = box.run {
        boxes[id] = this
        textSize = 17f
        typeface = Typeface.DEFAULT
        setTextColor(ConsoleActivity.INK)
        setPadding(page.dp(8), page.dp(8), 0, page.dp(8))
        isChecked = id in open.decision.selected
        setOnCheckedChangeListener { _, on ->
            open.select(id, on)
            show()
        }
    }

    private fun describe(choice: Choice) = SpannableStringBuilder(choice.name).apply {
        val start = length
        append("\n").append(choice.detail)
        setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(ConsoleActivity.MUTED), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** [next] is null while the Runtime cannot be reached. */
    fun update(next: AgentAccess?) {
        // In a new window the last state is shown before the connection is back.
        current = next?.takeIf { connection.ready }
        if (next != null) access = next
        val offered = if (access.serviceRevision == open.decision.revision) access.offered(open.decision) else emptyList()
        open.follow(next, offered)
        if (open.decision.selectsServices || selectsAgents) {
            options.show(offered)
            none.visibility = if (offered.isEmpty()) View.VISIBLE else View.GONE
        }
        show()
    }

    private fun show() {
        if (open.done) return dismiss()
        // While the answer is under way, leaving would hide it.
        dialog.setCancelable(!open.sending)
        confirm.isEnabled = open.canConfirm(current)
        deny?.isEnabled = open.canDeny(current) && (!asked || current?.appRequest(open.decision) != null)
        cancel.isEnabled = !open.sending
        boxes.values.forEach { it.isEnabled = !open.closed }
        val cancelText = if (open.closed && !open.sending) "关闭" else "取消"
        if (cancel.text != cancelText) cancel.text = cancelText
        val message = open.problem.orEmpty()
        if (problem.text.toString() != message) problem.text = message
        problem.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        if (!open.sending) {
            focused?.takeIf { it.isAttachedToWindow && it.isEnabled }?.requestFocus()
            focused = null
        }
    }

    private fun confirm() {
        if (!open.canConfirm(current)) return
        val decision = open.decision
        send(decision::submit)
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
}

internal fun Decision.submit(target: IAgentAccess): String {
    val original = revision ?: return "gone"
    val ids = selected.toTypedArray()
    return when (kind) {
        Decision.Kind.SERVICE_ALLOW, Decision.Kind.SERVICE_DISABLE, Decision.Kind.SERVICE_ENABLE, Decision.Kind.SERVICE_REMOVE -> {
            val identity = requireNotNull(app)
            target.decideService(original, requireNotNull(kind.serviceAction), identity.packageName, identity.uid, identity.certificate, ids)
        }
        Decision.Kind.TRUST -> target.editAgent(original, "trust", id, "", requireNotNull(app).uid, app.certificate, ids)
        Decision.Kind.ALLOW -> target.editAgent(original, "allow", id, code, -1, "", ids)
        Decision.Kind.CHANGE -> target.editAgent(original, "change", id, "", -1, "", ids)
        Decision.Kind.RESTORE -> target.restore(id)
        Decision.Kind.REMOVE -> target.removeTrust(id)
        Decision.Kind.REVOKE -> target.revoke(id)
    }
}
