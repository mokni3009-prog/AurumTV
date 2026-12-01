package com.aurumtv.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.aurumtv.app.R
import kotlin.math.roundToInt

/**
 * Vertical equalizer slider (prototype .eq-slider): rail, gold fill
 * from the zero line to the thumb, zero line, 24dp gold thumb.
 * Range [UiConstants.EQ_MIN_DB]..[UiConstants.EQ_MAX_DB], step
 * [UiConstants.EQ_STEP_DB]. Touch drags; D-pad LEFT/RIGHT adjust the
 * level (navigation plan §3.10); UP/DOWN move between bands (focus).
 */
class EqSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var gainDb: Float = 0f
        set(value) {
            field = value.coerceIn(UiConstants.EQ_MIN_DB, UiConstants.EQ_MAX_DB)
            onGainChanged?.invoke(field)
            invalidate()
        }

    var onGainChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold_14)
        style = Paint.Style.FILL
    }
    private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold_45)
        style = Paint.Style.FILL
    }
    private var fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.aurum_gold2)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    init {
        isFocusable = true
        isClickable = true
        // contentDescription is set per band by the host (frequency,
        // e.g. "31 Hz" — the prototype's aria-label for each slider).
    }

    private fun valueToY(value: Float): Float {
        val top = paddingTop + 5f * density
        val bottom = height - paddingBottom - 5f * density
        val frac = (UiConstants.EQ_MAX_DB - value) / (UiConstants.EQ_MAX_DB - UiConstants.EQ_MIN_DB)
        return top + frac * (bottom - top)
    }

    private fun yToValue(y: Float): Float {
        val top = paddingTop + 5f * density
        val bottom = height - paddingBottom - 5f * density
        val frac = ((y - top) / (bottom - top)).coerceIn(0f, 1f)
        val raw = UiConstants.EQ_MAX_DB - frac * (UiConstants.EQ_MAX_DB - UiConstants.EQ_MIN_DB)
        return (raw / UiConstants.EQ_STEP_DB).roundToInt() * UiConstants.EQ_STEP_DB
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val railW = 8f * density
        val top = paddingTop + 5f * density
        val bottom = height - paddingBottom - 5f * density
        canvas.drawRoundRect(cx - railW / 2, top, cx + railW / 2, bottom, railW / 2, railW / 2, railPaint)
        // Zero line.
        val zeroY = valueToY(0f)
        canvas.drawRect(cx - 14f * density, zeroY - 1f * density, cx + 14f * density, zeroY + 1f * density, zeroPaint)
        // Fill from zero to the thumb.
        val thumbY = valueToY(gainDb)
        val fillTop = minOf(zeroY, thumbY)
        val fillBottom = maxOf(zeroY, thumbY)
        fillPaint.shader = LinearGradient(
            0f, fillTop, 0f, fillBottom,
            intArrayOf(
                ContextCompat.getColor(context, R.color.aurum_gold_grad_start),
                ContextCompat.getColor(context, R.color.aurum_gold),
                ContextCompat.getColor(context, R.color.aurum_gold2),
            ),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(cx - railW / 2, fillTop, cx + railW / 2, fillBottom, railW / 2, railW / 2, fillPaint)
        // Thumb.
        val r = 12f * density
        thumbPaint.shader = LinearGradient(
            cx - r, thumbY - r, cx + r, thumbY + r,
            intArrayOf(
                ContextCompat.getColor(context, R.color.aurum_gold_grad_start),
                ContextCompat.getColor(context, R.color.aurum_gold),
                ContextCompat.getColor(context, R.color.aurum_gold2),
            ),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, thumbY, r, thumbPaint)
        canvas.drawCircle(cx, thumbY, r, thumbBorderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                gainDb = yToValue(event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                gainDb = yToValue(event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return when (keyCode) {
            // Plan §3.10: LEFT/RIGHT adjust the level; UP/DOWN move
            // focus between bands (default focus search — NOT consumed
            // here). Earlier code also mapped UP/DOWN to gain; fixed.
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                gainDb += UiConstants.EQ_STEP_DB
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                gainDb -= UiConstants.EQ_STEP_DB
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }
}
