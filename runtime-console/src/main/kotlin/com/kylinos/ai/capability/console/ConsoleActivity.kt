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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import android.widget.Toast
import kotlinx.serialization.json.JsonObject

internal enum class Page(val title: String, val icon: Int) {
    OVERVIEW("概览", R.drawable.nav_overview),
    ACCESS("接入", R.drawable.nav_access),
    SERVICES("Service", R.drawable.nav_services),
    CONNECTIONS("连接", R.drawable.nav_connections),
    LOG("日志", R.drawable.nav_log),
}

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
    private val overview by lazy { ItemList("运行概况") }
    private val wide get() = resources.configuration.screenWidthDp >= 870

    /** Narrower windows have the pages in a row above the content. */
    private val sidebar get() = resources.configuration.screenWidthDp >= 700

    private var page = Page.OVERVIEW
    private var log = LogBuffer()
    private var logState = StreamState()
    private var connectionState = StreamState()
    private val logLines = LogLines()
    private val logPage by lazy { StreamPage(this, logState, "过滤：应用、Service、能力或错误码", clear = { log.clear(); render() }) }
    private val connectionPage by lazy { StreamPage(this, connectionState, "过滤：应用、Service 或能力") }
    private val summary by lazy { summary() }
    private val scroll by lazy { SteadyScrollView(this).apply { id = R.id.page; isFillViewport = true } }
    private val pageTitle by lazy { label("", 21, INK, true) }
    private val copy by lazy { button("复制诊断信息", true).apply { setOnClickListener { copyDiagnostics() } } }
    private val tabs = Page.entries.associateWith { tab ->
        lazy {
            label(tab.title, 17, MUTED).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(14), 0)
                compoundDrawablePadding = dp(12)
                setCompoundDrawablesRelativeWithIntrinsicBounds(tab.icon, 0, 0, 0)
                isFocusable = true
                setOnClickListener { open(tab) }
            }
        }
    }
    private var waitingRequests = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val previous = lastNonConfigurationInstance as? Retained
        if (previous != null) {
            current = previous.status
            agentAccess = previous.access
            log = previous.log
            logState = previous.logState
            connectionState = previous.connectionState
        }
        page = previous?.page ?: savedInstanceState?.getString(PAGE)?.let { name -> Page.entries.find { it.name == name } } ?: Page.OVERVIEW
        setContentView(if (sidebar) withSidebar() else withTabs())
        connection = StatusConnection(this, log) {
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
        restored = if (previous != null) previous.open else savedInstanceState?.getString(DECISION)?.let(OpenDecision::decode)
        open(page)
    }

    private fun withSidebar() = LinearLayout(this).apply {
        keepClear(this)
        addView(column().apply {
            setBackgroundColor(PAPER)
            setPadding(dp(12), dp(14), dp(12), dp(12))
            addView(appTitle().apply { setPadding(dp(8), 0, 0, dp(18)) })
            tabs.values.forEach { addView(it.value, LayoutParams(-1, dp(48)).apply { bottomMargin = dp(4) }) }
        }, LayoutParams(dp(204), -1))
        addView(column().apply {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                val margin = dp(if (wide) 28 else 16)
                setPadding(margin, dp(10), margin, 0)
                minimumHeight = dp(62)
                addView(pageTitle, LayoutParams(0, -2, 1f))
                addView(copy, LayoutParams(-2, dp(48)))
            })
            addView(pages(), LayoutParams(-1, 0, 1f))
        }, LayoutParams(0, -1, 1f))
    }

    private fun withTabs() = column().apply {
        keepClear(this)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
            setBackgroundColor(PAPER)
            addView(appTitle(), LayoutParams(0, -2, 1f))
            addView(copy, LayoutParams(-2, dp(48)))
        })
        addView(HorizontalScrollView(context).apply {
            setBackgroundColor(PAPER)
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(context).apply {
                setPadding(dp(8), 0, dp(8), dp(8))
                tabs.values.forEach { addView(it.value, LayoutParams(-2, dp(48))) }
            })
        })
        addView(pages(), LayoutParams(-1, 0, 1f))
    }

    private fun appTitle() = label(getString(R.string.app_name), 20, INK, true).apply {
        gravity = Gravity.CENTER_VERTICAL
        val icon = getDrawable(R.drawable.ic_console)!!.apply { setBounds(0, 0, dp(34), dp(34)) }
        if (sidebar || resources.configuration.screenWidthDp >= 410) setCompoundDrawablesRelative(icon, null, null, null)
        compoundDrawablePadding = dp(10)
    }

    /** The keyboard counts as well, so that a list ends above it. */
    private fun keepClear(root: View) = root.setOnApplyWindowInsetsListener { view, insets ->
        val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }

    private fun pages() = FrameLayout(this).apply {
        val margin = dp(if (wide) 28 else 12)
        val content = column().apply {
            setPadding(margin, dp(12), margin, margin)
            addView(summary)
            addView(requests, spaced())
            addView(overview, spaced())
            addView(agents, spaced())
            addView(providers, spaced())
            addView(services, spaced())
        }
        // With an ID, the position survives a change of the window size.
        scroll.addView(FrameLayout(context).apply {
            addView(content, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val desired = minOf(right - left, dp(1200))
                if (content.layoutParams.width != desired) content.layoutParams = content.layoutParams.apply { width = desired }
            }
        })
        addView(scroll)
        for (stream in listOf(connectionPage, logPage)) {
            stream.setPadding(margin, dp(12), margin, dp(if (wide) 20 else 12))
            addView(stream)
        }
    }

    private fun open(target: Page) {
        if (target != page) scroll.scrollTo(0, 0)
        page = target
        connection.quick = target == Page.CONNECTIONS || target == Page.LOG
        pageTitle.text = target.title
        copy.visibility = if (target == Page.OVERVIEW) View.VISIBLE else View.GONE
        render()
        for ((tab, view) in tabs) view.value.apply {
            val selected = tab == target
            isSelected = selected
            stateDescription = if (selected) "当前页面" else null
            setTextColor(if (selected) GREEN else MUTED)
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            compoundDrawableTintList = ColorStateList.valueOf(if (selected) GREEN else MUTED)
            background = RippleDrawable(ColorStateList.valueOf(0x339ECCA9), surface(if (selected) SELECTED else PAPER, 10), null)
        }
    }

    private fun arrange() {
        fun View.on(vararg pages: Page, also: Boolean = true) {
            visibility = if (page in pages && also) View.VISIBLE else View.GONE
        }
        scroll.on(Page.OVERVIEW, Page.ACCESS, Page.SERVICES)
        connectionPage.on(Page.CONNECTIONS)
        logPage.on(Page.LOG)
        summary.on(Page.OVERVIEW)
        overview.on(Page.OVERVIEW)
        // Somebody is waiting for the user, so this is on the first page as well.
        requests.on(Page.OVERVIEW, Page.ACCESS, also = waitingRequests > 0)
        agents.on(Page.ACCESS)
        providers.on(Page.ACCESS)
        services.on(Page.SERVICES)
        tabs.getValue(Page.ACCESS).value.let { tab ->
            val title = Page.ACCESS.title + if (waitingRequests > 0) "（$waitingRequests 待处理）" else ""
            if (tab.text.toString() != title) tab.text = title
        }
    }

    /** The content is shown at once in the next window, so that the page has its height when the position is restored. */
    private class Retained(
        val status: ConsoleState, val access: AccessState, val open: OpenDecision?,
        val page: Page, val log: LogBuffer, val logState: StreamState, val connectionState: StreamState,
    )

    @Deprecated("The framework has no other way to hand over an object")
    override fun onRetainNonConfigurationInstance(): Any = Retained(
        current, agentAccess, dialog?.open ?: restored, page, log, logState, connectionState,
    )

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(PAGE, page.name)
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

    internal fun button(value: String, primary: Boolean) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 15f
        setTextColor(if (primary) PAPER else AMBER)
        setPadding(dp(16), 0, dp(16), 0)
        val shape = if (primary) surface(DARK, 10) else outlined(AMBER)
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
        val access = agentAccess.access
        val lines = logLines.of(log.entries, Naming(snapshot ?: JsonObject(emptyMap()), access))
        val unavailable = listOf(Row("状态暂不可用"))
        services.update((snapshot?.let(::catalogRows) ?: unavailable).map(::Item))
        overview.update((snapshot?.let { overviewRows(it, access, lines) } ?: unavailable).map { row ->
            val target = Page.entries.find { it.name == row.key }
            Item(row, if (target == null) emptyList() else listOf(Action(if (target == Page.SERVICES) "查看 Service" else "查看${target.title}", false) { open(target) }))
        })
        // Only the page in sight, because a list that is not laid out cannot keep its position.
        when (page) {
            Page.CONNECTIONS -> connectionPage.show(snapshot?.let { connectionItems(it, access) }.orEmpty(),
                if (snapshot == null) state.availability.title else "现在没有应用、智能体或虚拟机连接到 Runtime")
            Page.LOG -> logPage.show(lines, when {
                !log.supported -> "当前 Runtime 不提供日志，请更新 Runtime"
                snapshot == null -> state.availability.title
                else -> "还没有新的日志"
            })
            else -> Unit
        }
        renderProviders(agentAccess.access)
        renderAgents(agentAccess.access)
        arrange()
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
            val source = "配对码  ${readableCode(request.code)}    ·    ${source(request.uid)}"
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
        waitingRequests = waiting.size + apps.size
        requests.update(waiting + apps)
        addTrust.visibility = if (revision != null && access.supportsPicker) View.VISIBLE else View.GONE
        fun extra(id: String) = if (access?.trusted?.containsKey(id) == true) {
            listOf(Action("移出名单", false) { open(Decision(Decision.Kind.REMOVE, id, revision = revision)) })
        } else emptyList()
        fun AgentAccess.source(id: String, uid: Int): String {
            val app = trusted[id] ?: paired[id] ?: return source(uid)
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
            else -> "还没有允许任何智能体或应用。首次连接时会提交申请，显示在「概览」和本页上方。"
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

    internal fun source(uid: Int, detailed: Boolean = false) =
        if (uid == GUEST_UID) "来源  虚拟机" else "来源应用  ${sourceApp(uid, detailed)}"

    /** The system knows the UID of the other side. Several apps can share one. */
    private fun sourceApp(uid: Int, detailed: Boolean = false): String {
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
    internal fun outlined(color: Int = LINE) = surface(PAPER, 10).apply { setStroke(dp(1), color) }
    internal fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    internal fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    internal companion object {
        private const val DECISION = "decision"
        private const val PAGE = "page"
        val PAPER = 0xFFFCFDF9.toInt()
        val DARK = 0xFF193B33.toInt()
        val PALE = 0xFFC5E5D3.toInt()
        val GREEN = 0xFF275745.toInt()
        val INK = 0xFF152D26.toInt()
        val MUTED = 0xFF4A6158.toInt()
        val LINE = 0xFFDFE6DE.toInt()
        val AMBER = 0xFF8A4519.toInt()
        val RED = 0xFFB3261E.toInt()
        val SELECTED = 0xFFDDEBE0.toInt()
    }
}
