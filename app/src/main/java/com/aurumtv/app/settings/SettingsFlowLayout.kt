package com.aurumtv.app.settings

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/** Prototype `.seg { display:flex; flex-wrap:wrap; gap:6px }`. */
class SettingsFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {
    private val gapPx: Int = (6 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var lineWidth = 0
        var lineHeight = 0
        var totalHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight
            if (lineWidth > 0 && lineWidth + gapPx + childWidth > maxWidth) {
                totalHeight += lineHeight + gapPx
                lineWidth = 0
                lineHeight = 0
            }
            lineWidth += if (lineWidth == 0) childWidth else gapPx + childWidth
            lineHeight = max(lineHeight, childHeight)
        }
        totalHeight += lineHeight
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            totalHeight + paddingTop + paddingBottom,
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxWidth = r - l - paddingLeft - paddingRight
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var lineUsed = 0
        var y = paddingTop
        var lineHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (lineUsed > 0 && lineUsed + gapPx + child.measuredWidth > maxWidth) {
                lineUsed = 0
                y += lineHeight + gapPx
                lineHeight = 0
            }
            val offset = if (lineUsed == 0) 0 else lineUsed + gapPx
            val x = if (rtl) {
                r - l - paddingRight - offset - child.measuredWidth
            } else {
                paddingLeft + offset
            }
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            lineUsed = offset + child.measuredWidth
            lineHeight = max(lineHeight, child.measuredHeight)
        }
    }
}
