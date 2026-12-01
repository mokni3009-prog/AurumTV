package com.aurumtv.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.aurumtv.app.R

/**
 * Equalizer response curve (prototype .eq-curve svg): a smooth line
 * through the 10 band gains with a translucent gold fill underneath.
 */
class EqCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var gains: List<Float> = List(10) { 0f }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold_13)
        style = Paint.Style.FILL
    }

    fun setGains(newGains: List<Float>) {
        gains = newGains.map { it.coerceIn(UiConstants.EQ_MIN_DB, UiConstants.EQ_MAX_DB) }
        invalidate()
    }

    private fun point(i: Int): Pair<Float, Float> {
        val n = gains.size.coerceAtLeast(1)
        val x = if (n == 1) width / 2f else i * width.toFloat() / (n - 1)
        val frac = (UiConstants.EQ_MAX_DB - gains[i]) / (UiConstants.EQ_MAX_DB - UiConstants.EQ_MIN_DB)
        val y = paddingTop + frac * (height - paddingTop - paddingBottom)
        return x to y
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (gains.isEmpty() || width == 0 || height == 0) return
        val line = Path()
        val fill = Path()
        val (x0, y0) = point(0)
        line.moveTo(x0, y0)
        fill.moveTo(x0, height.toFloat())
        fill.lineTo(x0, y0)
        for (i in 1 until gains.size) {
            val (px, py) = point(i - 1)
            val (x, y) = point(i)
            val cx = (px + x) / 2f
            line.cubicTo(cx, py, cx, y, x, y)
            fill.cubicTo(cx, py, cx, y, x, y)
        }
        val (xl, yl) = point(gains.size - 1)
        fill.lineTo(xl, height.toFloat())
        fill.close()
        canvas.drawPath(fill, fillPaint)
        canvas.drawPath(line, linePaint)
    }
}
