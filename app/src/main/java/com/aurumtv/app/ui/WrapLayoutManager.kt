package com.aurumtv.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Circular wrap (navigation plan §7, decision 19): from the last item,
 * DOWN returns to the first; from the first, UP returns to the last.
 * [onFocusSearchFailed] returns a view — never null while the list is
 * non-empty (dpad-control §8: a focus walk from any edge must land
 * somewhere).
 */
class WrapLayoutManager @JvmOverloads constructor(
    context: Context,
    orientation: Int = RecyclerView.VERTICAL,
    reverseLayout: Boolean = false,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayoutManager(context, orientation, reverseLayout) {

    override fun onFocusSearchFailed(
        focused: View,
        direction: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State,
    ): View? {
        if (itemCount == 0) return null
        val parent = focused.parent as? ViewGroup ?: return null
        val fromBottom = direction == View.FOCUS_DOWN || direction == View.FOCUS_RIGHT
        val fromTop = direction == View.FOCUS_UP || direction == View.FOCUS_LEFT
        return when {
            fromBottom -> {
                // Past the last item → first item.
                findViewByPosition(0) ?: run {
                    scrollToPosition(0)
                    findViewByPosition(0)
                } ?: FocusFinder.getInstance().findNextFocus(parent, focused, direction)
            }
            fromTop -> {
                // Before the first item → last item.
                findViewByPosition(itemCount - 1) ?: run {
                    scrollToPosition(itemCount - 1)
                    findViewByPosition(itemCount - 1)
                } ?: FocusFinder.getInstance().findNextFocus(parent, focused, direction)
            }
            else -> super.onFocusSearchFailed(focused, direction, recycler, state)
        }
    }
}
