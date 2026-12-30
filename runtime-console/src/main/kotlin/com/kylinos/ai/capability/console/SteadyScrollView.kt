package com.kylinos.ai.capability.console

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView

/**
 * What the user reads stays where it is when something above it appears, grows or goes away. The view
 * with the focus counts most. At the very top nothing is held, so that something new there is seen.
 */
internal class SteadyScrollView(context: Context) : ScrollView(context) {
    private val area = Rect()

    /** The next layout scrolls to a view that got the focus. */
    private var revealing = false

    override fun requestChildFocus(child: View?, focused: View?) {
        if (isLayoutRequested) revealing = true
        super.requestChildFocus(child, focused)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val focused = findFocus()?.takeIf { it !== this && isOnScreen(it) }
        val held = if (scrollY > 0 && !revealing) focused ?: firstOnScreen(this) else null
        val offset = held?.let { locate(it).top - scrollY } ?: 0
        // The user may have moved it partly out of the way.
        val whole = focused?.takeIf { locate(it).let { area -> area.top >= scrollY && area.bottom <= scrollY + height } }
        super.onLayout(changed, left, top, right, bottom)
        revealing = false
        if (held != null) scrollTo(scrollX, locate(held).top - offset)
        if (whole != null) scrollBy(0, computeScrollDeltaToGetChildRectOnScreen(locate(whole)))
    }

    /** In the coordinates of the content, as of the last layout. */
    private fun locate(view: View): Rect = area.apply {
        set(0, 0, view.width, view.height)
        offsetDescendantRectToMyCoords(view, this)
    }

    private fun isOnScreen(view: View) =
        view.isLaidOut && view.height > 0 && locate(view).let { it.bottom > scrollY && it.top < scrollY + height }

    private fun firstOnScreen(group: ViewGroup): View? {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child.visibility != VISIBLE || !isOnScreen(child)) continue
            if (child !is ViewGroup) return child
            firstOnScreen(child)?.let { return it }
        }
        return null
    }
}
