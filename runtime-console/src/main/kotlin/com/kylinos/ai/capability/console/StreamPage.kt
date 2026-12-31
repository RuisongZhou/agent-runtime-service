package com.kylinos.ai.capability.console

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** How the user has set up a [StreamPage]. It outlives the window, which is made again for every new size. */
internal class StreamState {
    var filter = ""
    var level = Level.INFO
    var newestFirst = false

    /** What was there when the user paused. */
    var frozen: List<StreamItem>? = null

    /** The latest entry stays in sight, until the user scrolls away from it. */
    var following = true
}

/**
 * A list that goes on by itself and can be filtered and paused. With [clear] it is a log: the entries have levels, the
 * latest is at the end, and the list follows it. Otherwise it shows what there is now, from the top.
 */
internal class StreamPage(
    private val activity: ConsoleActivity,
    private val state: StreamState,
    hint: String,
    private val clear: (() -> Unit)? = null,
) : LinearLayout(activity) {
    private var latest = emptyList<StreamItem>()
    private var shown = emptyList<StreamItem>()
    private var message = ""

    /** The list must not change under the finger of the user. */
    private var scrolling = false

    private val latestOnTop get() = clear == null || state.newestFirst
    private val list = FollowingList()
    private val empty = activity.label("", 16, ConsoleActivity.MUTED).apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)) }
    private val count = activity.label("", 14, ConsoleActivity.MUTED)
    private val jump = activity.button("回到最新", true).apply {
        visibility = View.GONE
        setOnClickListener {
            state.following = true
            follow()
        }
    }
    private val pause = activity.button("", false).apply {
        setOnClickListener {
            state.frozen = if (state.frozen == null) latest else null
            refresh()
        }
    }
    private val order = activity.button("", false).apply {
        setOnClickListener {
            state.newestFirst = !state.newestFirst
            state.following = true
            refresh()
        }
    }

    init {
        orientation = VERTICAL
        val narrow = resources.configuration.screenWidthDp < 900
        val search = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        if (clear != null) search.addView(levels(), LayoutParams(dp(136), dp(48)).apply { rightMargin = dp(10) })
        search.addView(filter(hint), LayoutParams(0, dp(48), 1f))
        val tools = LinearLayout(activity)
        val buttons = if (clear == null) listOf(pause) else listOf(pause, order,
            activity.button("复制", false).apply { setOnClickListener { copy() } },
            activity.button("清除", true).apply { setOnClickListener { clear(clear) } })
        buttons.forEachIndexed { index, button ->
            tools.addView(button, LayoutParams(-2, dp(48)).apply { if (index > 0 || !narrow) leftMargin = dp(10) })
        }
        if (narrow) {
            addView(search, LayoutParams(-1, -2))
            addView(tools, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        } else {
            search.addView(tools)
            addView(search, LayoutParams(-1, -2))
        }
        addView(count, LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
        addView(FrameLayout(activity).apply {
            background = activity.surface(ConsoleActivity.PAPER, 12)
            clipToOutline = true
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            addView(jump, FrameLayout.LayoutParams(-2, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
        }, LayoutParams(-1, 0, 1f))
    }

    private fun levels() = Spinner(activity).apply {
        background = activity.outlined()
        foreground = InsetDrawable(activity.getDrawable(R.drawable.ic_expand), 0, 0, dp(8), 0)
        foregroundGravity = Gravity.END or Gravity.CENTER_VERTICAL
        val names = listOf("全部", "警告和错误", "仅错误")
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, names).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        setSelection(state.level.ordinal)
        contentDescription = "日志级别"
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (state.level.ordinal == position) return
                state.level = Level.entries[position]
                refresh()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun filter(hint: String) = EditText(activity).apply {
        this.hint = hint
        textSize = 15f
        setTextColor(ConsoleActivity.INK)
        background = activity.outlined()
        setPadding(dp(14), 0, dp(14), 0)
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE
        setText(state.filter)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable) {
                state.filter = text.toString()
                refresh()
            }
        })
    }

    /** [message] explains why there is nothing. */
    fun show(items: List<StreamItem>, message: String) {
        latest = items
        this.message = message
        refresh()
    }

    private fun refresh() {
        // The end of the movement brings it up to date.
        if (scrolling) return
        val source = state.frozen ?: latest
        val words = wordsOf(state.filter)
        val fitting = source.filter { it.level >= state.level && it.matches(words) }
        pause.text = if (state.frozen == null) "暂停" else "继续"
        order.text = if (state.newestFirst) "最新在下" else "最新在上"
        val last = source.lastOrNull()?.key
        val missed = if (clear == null || state.frozen == null) 0 else latest.size - 1 - latest.indexOfLast { it.key == last }
        count.text = listOfNotNull(
            if (fitting.size == source.size) "${source.size} 条" else "显示 ${fitting.size} 条，共 ${source.size} 条",
            if (state.frozen == null) null else "已暂停" + if (missed > 0) "，之后又有 $missed 条" else "",
        ).joinToString("    ·    ")
        empty.text = if (source.isEmpty()) message else "没有符合条件的内容"
        empty.visibility = if (fitting.isEmpty()) View.VISIBLE else View.GONE
        replace(if (clear != null && state.newestFirst) fitting.asReversed() else fitting)
        jump.visibility = if (clear != null && !state.following && shown.isNotEmpty()) View.VISIBLE else View.GONE
    }

    /** What the user reads stays where it is, although the oldest entries go away and new ones may come in above it. */
    private fun replace(items: List<StreamItem>) {
        if (items == shown) return
        val position = list.firstVisiblePosition
        val top = list.getChildAt(0)?.let { it.top - list.listPaddingTop }
        val key = shown.getOrNull(position)?.key
        shown = items
        adapter.notifyDataSetChanged()
        // A new window has no position to keep.
        if (top == null) state.following = true
        if (state.following || top == null) return follow()
        val index = items.indexOfFirst { it.key == key }
        list.setSelectionFromTop(if (index >= 0) index else if (latestOnTop) minOf(position, items.lastIndex) else 0, if (index >= 0) top else 0)
    }

    private fun follow() {
        if (shown.isNotEmpty()) list.setSelection(if (latestOnTop) 0 else shown.lastIndex)
        jump.visibility = View.GONE
    }

    private fun isAtLatest(): Boolean {
        val children = list.childCount
        if (children == 0) return true
        return if (latestOnTop) list.firstVisiblePosition == 0 && list.getChildAt(0).top >= list.listPaddingTop
        else list.lastVisiblePosition == shown.lastIndex && list.getChildAt(children - 1).bottom <= list.height - list.listPaddingBottom
    }

    private fun clear(action: () -> Unit) {
        action()
        latest = emptyList()
        if (state.frozen != null) state.frozen = latest
        state.following = true
        refresh()
    }

    private fun copy() {
        var size = 0
        // The clipboard is as limited as every Binder call.
        val lines = (if (latestOnTop) shown.asReversed() else shown).map { it.toString() }.takeLastWhile { line -> (size + line.length < MAX_COPY).also { size += line.length + 1 } }
        if (lines.isEmpty()) return
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Runtime 日志", lines.joinToString("\n")))
        Toast.makeText(activity, "已复制 ${lines.size} 条", Toast.LENGTH_SHORT).show()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup) =
            (recycled as? ItemView ?: ItemView()).apply { show(shown[position]) }
    }

    init {
        list.adapter = adapter
        list.setOnScrollListener(list)
    }

    private inner class ItemView : LinearLayout(activity) {
        private val head = activity.label("", 14, ConsoleActivity.MUTED)
        private val body = activity.label("", 16, ConsoleActivity.INK)

        init {
            orientation = VERTICAL
            setPadding(dp(16), dp(9), dp(16), dp(9))
            addView(head)
            addView(body, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }

        fun show(item: StreamItem) {
            val color = when (item.level) {
                Level.INFO -> ConsoleActivity.GREEN
                Level.WARN -> ConsoleActivity.AMBER
                Level.ERROR -> ConsoleActivity.RED
            }
            val line = SpannableStringBuilder(item.meta).append(if (item.meta.isEmpty()) "" else "   ")
            val start = line.length
            line.append(item.tag)
            line.setSpan(ForegroundColorSpan(color), start, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            line.setSpan(StyleSpan(Typeface.BOLD), start, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            head.text = line
            body.text = item.body
        }
    }

    /** Tells movements of the user from those that a new entry or another height causes. */
    private inner class FollowingList : ListView(activity), AbsListView.OnScrollListener {
        private var layingOut = false

        init {
            divider = ColorDrawable(ConsoleActivity.LINE)
            dividerHeight = dp(1)
            selector = ColorDrawable(0)
        }

        override fun layoutChildren() {
            layingOut = true
            super.layoutChildren()
            layingOut = false
            // With all of it in sight there is nothing to go back to.
            if (!state.following && childCount == shown.size && isAtLatest()) {
                state.following = true
                post { if (state.following) jump.visibility = View.GONE }
            }
        }

        override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
            super.onSizeChanged(width, height, oldWidth, oldHeight)
            if (state.following) post { if (state.following) follow() }
        }

        override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {
            if (layingOut || isLayoutRequested) return
            state.following = isAtLatest()
            jump.visibility = if (clear != null && !state.following) View.VISIBLE else View.GONE
        }

        override fun onScrollStateChanged(view: AbsListView?, state: Int) {
            scrolling = state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
            if (!scrolling) refresh()
        }
    }

    private fun dp(value: Int) = activity.dp(value)

    private companion object {
        const val MAX_COPY = 200_000
    }
}
