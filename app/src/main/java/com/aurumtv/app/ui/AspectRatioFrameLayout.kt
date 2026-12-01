package com.aurumtv.app.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * Fixed-aspect-ratio container (prototype .preview-screen aspect-ratio
 * 16/8.2). Width is determined by the parent; height follows.
 */
class AspectRatioFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** Width : height, prototype default 16 : 8.2. */
    var ratioW: Float = 16f
    var ratioH: Float = 8.2f

    fun setRatio(w: Float, h: Float) {
        ratioW = w
        ratioH = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (width * ratioH / ratioW).toInt()
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
    }
}
