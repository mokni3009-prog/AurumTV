package com.aurumtv.app.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * Marquee on focus (navigation plan §0 rule 2): long names scroll
 * smoothly while the view is focused, and only while focused.
 * Used for package / channel / movie / series names.
 */
class MarqueeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    init {
        ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
        marqueeRepeatLimit = -1
        setSingleLine(true)
        isFocusable = false
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        isSelected = focused
    }

    /**
     * The row is the focusable element; the name scrolls when the ROW
     * is focused. Call from the row's focus-change listener.
     */
    fun setRowFocused(focused: Boolean) {
        isSelected = focused
    }
}
