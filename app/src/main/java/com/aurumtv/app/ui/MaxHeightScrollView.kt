package com.aurumtv.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.ScrollView

/**
 * Android mapping of the prototype card rule
 * `max-height: calc(100dvh - 36px); overflow-y: auto`.
 *
 * The card keeps its border/background visible at the capped height and
 * its content scrolls inside, starting at the true top. This replaces
 * the old centred ScrollView child, whose top could start above the
 * reachable scroll origin on short landscape phones.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedHeightSpec = if (maxHeightPx == Int.MAX_VALUE) {
            heightMeasureSpec
        } else {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            when (mode) {
                MeasureSpec.EXACTLY -> MeasureSpec.makeMeasureSpec(
                    minOf(size, maxHeightPx),
                    MeasureSpec.EXACTLY,
                )
                MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(
                    minOf(size, maxHeightPx),
                    MeasureSpec.AT_MOST,
                )
                else -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            }
        }
        super.onMeasure(widthMeasureSpec, cappedHeightSpec)
    }
}
