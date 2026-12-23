package dev.moss.runtime.console

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class ConsoleActivity : Activity() {
    private lateinit var connection: StatusConnection
    private var current = ConsoleState(Availability.CONNECTING)
    private val status by lazy { label("", 30, PAPER, true) }
    private val detail by lazy { label("", 16, PALE) }
    private val version by lazy { label("", 19, PAPER, true) }
    private val uptime by lazy { label("", 19, PAPER, true) }
    private val services by lazy { Panel("Service 目录") }
    private val activity by lazy { Panel("当前活动") }
    private val events by lazy { Panel("最近事件") }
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
        val scroll = ScrollView(this).apply { isFillViewport = true }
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
        if (wide) {
            val columns = LinearLayout(this)
            columns.addView(services, LayoutParams(0, -2, 1.15f).apply { rightMargin = dp(20) })
            val right = column()
            right.addView(activity)
            right.addView(events, spaced())
            columns.addView(right, LayoutParams(0, -2, 1f))
            content.addView(columns, spaced())
        } else {
            content.addView(services, spaced())
            content.addView(activity, spaced())
            content.addView(events, spaced())
        }
        setContentView(root)
        connection = StatusConnection(this, ::render)
        render(current)
    }

    override fun onStart() {
        super.onStart()
        connection.start()
    }

    override fun onStop() {
        connection.stop()
        super.onStop()
    }

    override fun onDestroy() {
        connection.close()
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
        val copy = Button(this@ConsoleActivity).apply {
            text = "复制诊断信息"
            textSize = 15f
            setTextColor(PAPER)
            setPadding(dp(16), 0, dp(16), 0)
            background = RippleDrawable(ColorStateList.valueOf(0x339ECCA9), surface(DARK, 10), null)
            setOnClickListener { copyDiagnostics() }
        }
        addView(copy, LayoutParams(-2, dp(48)))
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

    private fun render(state: ConsoleState) {
        current = state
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
        services.update(snapshot?.let(::catalogRows) ?: unavailable)
        activity.update(snapshot?.let(::activityRows) ?: unavailable)
        events.update(snapshot?.let(::eventRows) ?: unavailable)
    }

    private inner class Panel(title: String) : LinearLayout(this@ConsoleActivity) {
        private var previous = emptyList<Row>()

        init {
            orientation = VERTICAL
            background = surface(PAPER, 16)
            val margin = dp(if (wide) 24 else 16)
            setPadding(margin, dp(18), margin, dp(8))
            addView(label(title, 22, INK, true))
        }

        fun update(rows: List<Row>) {
            if (rows == previous) return
            previous = rows
            removeViews(1, childCount - 1)
            for (row in rows) {
                addView(View(context).apply { setBackgroundColor(LINE) }, LayoutParams(-1, dp(1)).apply { topMargin = dp(14) })
                addView(label(row.title, 18, if (row.warning) AMBER else GREEN, true), spaced())
                if (row.detail.isNotBlank()) addView(label(row.detail, 16, MUTED).apply {
                    setLineSpacing(dp(5).toFloat(), 1f)
                    setPadding(0, dp(5), 0, dp(6))
                })
            }
        }
    }

    private fun copyDiagnostics() {
        val state = current
        val diagnostic = buildString {
            appendLine("Runtime 状态 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Runtime APK ${state.installedVersion ?: "—"}  ${state.availability.title}")
            append(state.snapshot?.let { PRETTY.encodeToString(JsonObject.serializer(), it) } ?: state.availability.detail)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Runtime 诊断", diagnostic))
    }

    private fun label(value: String, size: Int, color: Int, strong: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (strong) typeface = Typeface.DEFAULT_BOLD
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced() = LayoutParams(-1, -2).apply { topMargin = dp(if (wide) 16 else 12) }
    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        val PAPER = 0xFFFCFDF9.toInt()
        val DARK = 0xFF193B33.toInt()
        val PALE = 0xFFC5E5D3.toInt()
        val GREEN = 0xFF275745.toInt()
        val INK = 0xFF152D26.toInt()
        val MUTED = 0xFF4A6158.toInt()
        val LINE = 0xFFDFE6DE.toInt()
        val AMBER = 0xFF8A4519.toInt()
        val PRETTY = Json { prettyPrint = true }
    }
}
