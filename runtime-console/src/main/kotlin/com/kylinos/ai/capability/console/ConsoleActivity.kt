package com.kylinos.ai.capability.console

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import android.widget.Toast

class ConsoleActivity : Activity() {
    private lateinit var connection: StatusConnection
    private lateinit var access: AccessConnection
    private var current = ConsoleState(Availability.CONNECTING)
    private var agentAccess = AccessState(null, "正在读取接入状态。")
    private var dialog: DecisionDialog? = null

    /** From a dialog that was open before the window was made again. */
    private var restored: OpenDecision? = null
    private val status by lazy { label("", 30, PAPER, true) }
    private val detail by lazy { label("", 16, PALE) }
    private val version by lazy { label("", 19, PAPER, true) }
    private val uptime by lazy { label("", 19, PAPER, true) }
    private val requests by lazy { ItemList("等待允许的智能体和应用") }
    private var picker: AlertDialog? = null
    private val addTrust by lazy {
        button("添加受信应用", true).apply { setOnClickListener { chooseApp() } }
    }
    private val agents by lazy { ItemList("智能体接入", addTrust) }
    private val providers by lazy { ItemList("提供服务的应用") }
    private val services by lazy { ItemList("Service 目录") }
    private val activity by lazy { ItemList("当前活动") }
    private val events by lazy { ItemList("最近事件") }
    private val wide get() = resources.configuration.screenWidthDp >= 870

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column()
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        root.addView(toolbar())
        // With an ID, the position survives a change of the window size.
        val scroll = SteadyScrollView(this).apply { id = R.id.page; isFillViewport = true }
        val page = FrameLayout(this)
        val content = column().apply {
            val margin = dp(if (wide) 28 else 12)
            setPadding(margin, margin, margin, margin)
        }
        page.addView(content, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        page.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val desired = minOf(right - left, dp(1520))
            if (content.layoutParams.width != desired) content.layoutParams = content.layoutParams.apply { width = desired }
        }
        scroll.addView(page)
        root.addView(scroll, LayoutParams(-1, 0, 1f))
        content.addView(summary())
        content.addView(requests, spaced())
        if (wide) {
            val columns = LinearLayout(this)
            val left = column()
            left.addView(agents)
            left.addView(providers, spaced())
            left.addView(services, spaced())
            columns.addView(left, LayoutParams(0, -2, 1.15f).apply { rightMargin = dp(20) })
            val right = column()
            right.addView(activity)
            right.addView(events, spaced())
            columns.addView(right, LayoutParams(0, -2, 1f))
            content.addView(columns, spaced())
        } else {
            content.addView(agents, spaced())
            content.addView(providers, spaced())
            content.addView(services, spaced())
            content.addView(activity, spaced())
            content.addView(events, spaced())
        }
        setContentView(root)
        connection = StatusConnection(this) {
            // Coming back or in a window of another size, the page keeps its content, height and position
            // until the first answer.
            if (it.availability != Availability.CONNECTING || current.snapshot == null) {
                current = it
                render()
                access.follow(it.availability)
            }
        }
        access = AccessConnection(this) {
            agentAccess = it
            render()
        }
        val previous = lastNonConfigurationInstance as? Retained
        if (previous != null) {
            current = previous.status
            agentAccess = previous.access
        }
        restored = if (previous != null) previous.open else savedInstanceState?.getString(DECISION)?.let(OpenDecision::decode)
        render()
    }

    /** The content is shown at once in the next window, so that the page has its height when the position is restored. */
    private class Retained(val status: ConsoleState, val access: AccessState, val open: OpenDecision?)

    @Deprecated("The framework has no other way to hand over an object")
    override fun onRetainNonConfigurationInstance(): Any = Retained(current, agentAccess, dialog?.open ?: restored)

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        (dialog?.open ?: restored)?.let { state.putString(DECISION, it.encode()) }
    }

    override fun onStart() {
        super.onStart()
        connection.start()
    }

    override fun onStop() {
        connection.stop()
        access.close()
        // Until the state is read again after coming back.
        dialog?.update(null)
        super.onStop()
    }

    override fun onDestroy() {
        connection.close()
        access.shutdown()
        picker?.dismiss()
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun toolbar() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(10), dp(18), dp(10))
        setBackgroundColor(PAPER)
        val title = label(getString(R.string.app_name), 21, INK, true)
        if (resources.configuration.screenWidthDp >= 410) {
            title.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_console, 0, 0, 0)
            title.compoundDrawablePadding = dp(12)
        }
        addView(title, LayoutParams(0, -2, 1f))
        addView(button("复制诊断信息", true).apply { setOnClickListener { copyDiagnostics() } }, LayoutParams(-2, dp(48)))
    }

    private fun button(value: String, primary: Boolean) = Button(this).apply {
        text = value
        textSize = 15f
        setTextColor(if (primary) PAPER else AMBER)
        setPadding(dp(16), 0, dp(16), 0)
        val shape = surface(if (primary) DARK else PAPER, 10).apply { if (!primary) setStroke(dp(1), AMBER) }
        background = RippleDrawable(ColorStateList.valueOf(0x339ECCA9), shape, null)
    }

    private fun summary() = column().apply {
        background = surface(DARK, 18)
        val margin = dp(if (wide) 28 else 16)
        setPadding(margin, dp(20), margin, dp(20))
        val state = column().apply {
            addView(label("运行状态", 15, PALE))
            addView(status)
            addView(detail)
        }
        val metrics = LinearLayout(this@ConsoleActivity)
        metrics.addView(metric("Runtime 版本", version), LayoutParams(0, -2, 1.6f))
        metrics.addView(metric("运行时长", uptime), LayoutParams(0, -2, 1f))
        if (wide) {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(state, LayoutParams(0, -2, 1f))
            addView(metrics, LayoutParams(0, -2, 1.25f))
        } else {
            addView(state)
            addView(metrics, spaced())
        }
    }

    private fun metric(title: String, value: TextView) = column().apply {
        setPadding(0, 0, dp(10), 0)
        addView(label(title, 15, PALE))
        addView(value)
    }

    private fun render() {
        val state = current
        val snapshot = state.snapshot
        status.text = state.availability.title
        detail.text = when (snapshot?.value("foreground")) {
            "true" -> "前台服务已启动"
            "false" -> "核心进程在线，前台服务未启动"
            else -> state.availability.detail
        }
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        version.text = state.installedVersion ?: "—"
        uptime.text = snapshot?.number("uptimeMillis")?.let(::duration) ?: "—"
        val unavailable = listOf(Row("状态暂不可用"))
        val caller = { id: String -> callerLabel(id, agentAccess.access) }
        services.update((snapshot?.let(::catalogRows) ?: unavailable).map(::Item))
        activity.update((snapshot?.let { activityRows(it, caller) } ?: unavailable).map(::Item))
        events.update((snapshot?.let { eventRows(it, caller) } ?: unavailable).map(::Item))
        renderProviders(agentAccess.access)
        renderAgents(agentAccess.access)
    }

    private fun renderProviders(access: AgentAccess?) {
        if (access?.serviceRevision == null) {
            val message = if (access == null) agentAccess.message else "当前 Runtime 仅支持查看。请更新 Runtime 后再管理服务和智能体。"
            return providers.update(listOf(Item(Row("", message, key = "unavailable"))))
        }
        val items = buildList {
            serviceWarning(access.serviceError)?.let { add(Item(Row(it, warning = true, key = "serviceError"))) }
            for (provider in access.serviceApps.sortedBy { it.state }) {
                val actions = provider.actions.map { kind ->
                    val label = if (kind == Decision.Kind.SERVICE_ALLOW) "查看并允许" else kind.confirm
                    Action(label, kind == Decision.Kind.SERVICE_ALLOW || kind == Decision.Kind.SERVICE_ENABLE) {
                        open(Decision(kind, provider.app.packageName, app = provider.app, revision = access.serviceRevision))
                    }
                }
                add(Item(provider.row(), actions))
            }
        }
        providers.update(items.ifEmpty { listOf(Item(Row("还没有发现提供服务的应用。"))) })
    }

    private fun renderAgents(access: AgentAccess?) {
        val revision = access?.serviceRevision?.takeIf { access.enabled }
        val waiting = access?.requests.orEmpty().map { request ->
            val source = "配对码  ${readableCode(request.code)}    ·    来源应用  ${sourceApp(request.uid)}"
            Item(Row("${access!!.label(request.id)}  申请接入", source, true, request.id + request.code), if (revision == null) emptyList() else listOf(Action("处理申请", true) {
                open(Decision(Decision.Kind.ALLOW, request.id, request.code, revision = revision))
            }))
        }
        val apps = access?.appRequests.orEmpty().map { request ->
            val replacement = access!!.isReplacement(request)
            val source = request.app.packageName + "\n签名证书 SHA-256  " + request.app.fingerprint +
                if (replacement) "\n名单里有同包名、不同证书的应用。确认是正常换证书后，先移出旧记录再处理。" else ""
            Item(Row("应用「${request.app.label}」申请使用服务", source, true, request.id), if (revision == null || replacement) emptyList() else listOf(
                Action("处理申请", true) { open(Decision(Decision.Kind.TRUST, request.app.packageName, app = request.app, revision = revision)) },
            ))
        }
        requests.visibility = if (waiting.isEmpty() && apps.isEmpty()) View.GONE else View.VISIBLE
        requests.update(waiting + apps)
        addTrust.visibility = if (revision != null && access.supportsPicker) View.VISIBLE else View.GONE
        fun extra(id: String) = if (access?.trusted?.containsKey(id) == true) {
            listOf(Action("移出名单", false) { open(Decision(Decision.Kind.REMOVE, id, revision = revision)) })
        } else emptyList()
        fun AgentAccess.source(id: String, uid: Int): String {
            val app = trusted[id] ?: paired[id] ?: return "来源应用  " + sourceApp(uid)
            val origin = if (id in paired) "配对应用  " + app.packageName + "\n" else ""
            val warning = if (id in unverified) "\n当前安装身份不符或无法核实" else ""
            return origin + "签名证书 SHA-256  " + app.fingerprint + warning
        }
        fun title(id: String) = if (id in access!!.trusted) "受信应用 · " + access.label(id) else access.label(id)
        val allowed = access?.agents.orEmpty().sortedByDescending { it.id in access!!.trusted }.map { agent ->
            val state = when {
                agent.streams == 0 -> "未连接"
                agent.streams == 1 -> "已连接"
                else -> "已连接（" + agent.streams + " 条）"
            }
            val detail = "可用服务  " + agent.services.joinToString("、", transform = access!!::serviceName) + "\n" + access.source(agent.id, agent.uid)
            Item(Row(title(agent.id) + "    " + state, detail, key = agent.id), if (revision == null) emptyList() else listOf(
                Action("修改服务", true) { open(Decision(Decision.Kind.CHANGE, agent.id, selected = agent.services.toSet(), revision = revision)) },
                Action("撤销接入", false) { open(Decision(Decision.Kind.REVOKE, agent.id, revision = revision)) },
            ) + extra(agent.id))
        }
        val revoked = access?.revoked.orEmpty().map { agent ->
            val detail = "恢复后可用  " + agent.services.joinToString("、", transform = access!!::serviceName) + "\n" + access.source(agent.id, agent.uid)
            val row = Row(title(agent.id) + "    已撤销", detail, true, "revoked:" + agent.id)
            Item(row, if (revision == null) emptyList() else listOf(Action("恢复接入", true) { restoreAccess(agent.id, revision) }) + extra(agent.id))
        }
        val empty = when {
            access == null -> agentAccess.message
            !access.enabled -> "当前 Runtime 没有开放智能体接入。"
            else -> "还没有允许任何智能体或应用。首次连接时会提交申请，显示在页面上方。"
        }
        val unsaved = Item(Row(
            "撤销还没有保存", "撤销已经生效，但 Runtime 没能写入存储，正在自动重试。保存成功后这条提示会消失，在此之前请不要重启设备。", true, "unsaved",
        ))
        agents.update(listOfNotNull(unsaved.takeIf { access?.unsaved == true }) + (allowed + revoked).ifEmpty { listOf(Item(Row("", empty, key = "empty"))) })
        dialog?.update(access)
        // Only with the current state, because the request may have ended meanwhile.
        if (access != null && dialog == null) restored?.let(::open)
    }

    private fun chooseApp() {
        addTrust.isEnabled = false
        access.apps { choices ->
            addTrust.isEnabled = true
            val latest = agentAccess.access ?: return@apps
            val revision = latest.serviceRevision ?: return@apps
            if (!access.ready || !latest.supportsPicker || isDestroyed || isFinishing) return@apps
            val listed = latest.trusted.values.map { it.packageName }.toSet()
            picker = pickApp(choices.filterNot { it.packageName in listed }) { app ->
                open(Decision(Decision.Kind.TRUST, app.packageName, app = app, revision = revision))
            }
        }
    }

    private fun restoreAccess(id: String, revision: String) {
        val state = agentAccess.access ?: return
        if (!access.ready || state.serviceRevision != revision) return
        val app = state.trusted[id]
        if (app != null) return open(Decision(Decision.Kind.RESTORE, id, app = app, revision = revision))
        access.decide({ it.restore(id) }) { outcome ->
            val message = when (outcome) {
                "done" -> return@decide
                "gone" -> "这条撤销记录已失效，请查看最新状态。"
                "full" -> "已达到授权数量上限，请先撤销其他智能体的接入。"
                OpenDecision.LOST -> "与 Runtime 的连接中断，请核对接入状态。"
                else -> "未能保存，接入没有恢复，请重试。"
            }
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun open(decision: Decision) = open(OpenDecision(decision))

    private fun open(decision: OpenDecision) {
        val access = agentAccess.access ?: return
        restored = null
        // The answer may have arrived while there was no window.
        if (dialog != null || isFinishing || decision.done) return
        dialog = DecisionDialog(this, this.access, decision, access) { dialog = null }
    }

    /** The system knows the UID of the other side. Several apps can share one. */
    internal fun sourceApp(uid: Int, detailed: Boolean = false): String {
        val names = packageManager.getPackagesForUid(uid).orEmpty().sorted().mapNotNull { name ->
            try {
                val label = packageManager.getApplicationLabel(packageManager.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0)))
                if (detailed) "$label（$name）" else "$label"
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }
        return names.joinToString("、").ifEmpty { "UID $uid" }
    }

    private class Action(val label: String, val primary: Boolean, val run: () -> Unit)
    private class Item(val row: Row, val actions: List<Action> = emptyList())

    /** A row stays in place while its text changes, so neither the focus nor a screen reader loses it. */
    private inner class ItemList(title: String, action: Button? = null) : LinearLayout(this@ConsoleActivity) {
        private val rows = KeyedChildren<Item, ItemView>(
            key = { item -> item.row.key + "|" + item.actions.joinToString { it.label } },
            create = { ItemView(it.actions) },
            update = { view, item -> view.update(item) },
            insert = { view, index -> addView(view, index + 1) },
            remove = ::removeView,
        )

        init {
            orientation = VERTICAL
            background = surface(PAPER, 16)
            val margin = dp(if (wide) 24 else 16)
            setPadding(margin, dp(18), margin, dp(12))
            if (action == null) addView(label(title, 22, INK, true)) else addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                if (resources.configuration.screenWidthDp < 380) orientation = VERTICAL
                addView(label(title, 22, INK, true), if (orientation == VERTICAL) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f))
                addView(action, LayoutParams(-2, dp(48)))
            })
        }

        fun update(items: List<Item>) = rows.show(items)
    }

    private inner class ItemView(actions: List<Action>) : LinearLayout(this@ConsoleActivity) {
        private val title = label("", 18, GREEN, true)
        private val detail = label("", 16, MUTED).apply {
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, dp(5), 0, dp(6))
        }
        private val buttons = actions.map { button(it.label, it.primary) }

        init {
            orientation = VERTICAL
            addView(View(context).apply { setBackgroundColor(LINE) }, LayoutParams(-1, dp(1)).apply { topMargin = dp(14) })
            addView(title, spaced())
            addView(detail)
            val perLine = if (!wide && resources.configuration.screenWidthDp < 460) 2 else 3
            buttons.chunked(perLine).forEach { row ->
                addView(LinearLayout(context).apply {
                    row.forEach { addView(it, LayoutParams(-2, dp(48)).apply { rightMargin = dp(12) }) }
                }, LayoutParams(-1, -2).apply { topMargin = dp(6) })
            }
        }

        fun update(item: Item) {
            title.replace(item.row.title)
            title.setTextColor(if (item.row.warning) AMBER else GREEN)
            detail.replace(item.row.detail)
            buttons.zip(item.actions) { button, action -> button.setOnClickListener { action.run() } }
        }

        /** Setting the same text would still lay out the page and interrupt a screen reader. */
        private fun TextView.replace(value: String) {
            if (text.toString() != value) text = value
            visibility = if (value.isBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun copyDiagnostics() {
        val diagnostic = diagnosticText(current, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Runtime 诊断", diagnostic))
    }

    internal fun label(value: String, size: Int, color: Int, strong: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (strong) typeface = Typeface.DEFAULT_BOLD
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    internal fun spaced() = LayoutParams(-1, -2).apply { topMargin = dp(if (wide) 16 else 12) }
    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    internal fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    internal companion object {
        private const val DECISION = "decision"
        val PAPER = 0xFFFCFDF9.toInt()
        val DARK = 0xFF193B33.toInt()
        val PALE = 0xFFC5E5D3.toInt()
        val GREEN = 0xFF275745.toInt()
        val INK = 0xFF152D26.toInt()
        val MUTED = 0xFF4A6158.toInt()
        val LINE = 0xFFDFE6DE.toInt()
        val AMBER = 0xFF8A4519.toInt()
    }
}
