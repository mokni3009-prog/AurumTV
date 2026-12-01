package com.aurumtv.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.aurumtv.app.R

/**
 * Long-press progress ring: a gold arc that fills over
 * [UiConstants.LONG_PRESS_MS] while the user holds a row, so the
 * 500 ms management-window gesture (decision 41) is visible before
 * it fires. Drawn as an overlay around the pressed view by the caller.
 */
class LongPressRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold)
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }

    /** 0..1 progress. */
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            visibility = if (field > 0f) VISIBLE else GONE
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress <= 0f) return
        val inset = arcPaint.strokeWidth / 2f + 2f
        val rect = RectF(inset, inset, width - inset, height - inset)
        canvas.drawArc(rect, -90f, 360f * progress, false, arcPaint)
    }
}
