package com.aurumtv.app.ui

import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * 500 ms long-press (navigation plan §0 rule 8, touch-views-gestures):
 * the timeout comes from [UiConstants.LONG_PRESS_MS]; a haptic tick
 * fires when the press is recognised. Touch only — D-pad long-press
 * (DPAD_CENTER held) is routed by [AurumActivity] to the same callback
 * through [AurumActivity.registerLongPress].
 */
object LongPressHelper {

    fun attach(view: View, onLongPress: () -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        var fired = false
        val runnable = Runnable {
            fired = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fired = false
                    handler.postDelayed(runnable, UiConstants.LONG_PRESS_MS)
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(runnable)
                    // A short tap is a normal click (return false). Once
                    // the long-press fired, consume UP so the click does
                    // not also run and fight the management panel
                    // (owner defect 2026-12-02).
                    val consume = fired
                    fired = false
                    consume
                }
                MotionEvent.ACTION_MOVE -> {
                    // Leaving the view cancels the press.
                    if (!isInside(view, event)) handler.removeCallbacks(runnable)
                    false
                }
                else -> false
            }
        }
    }

    private fun isInside(view: View, event: MotionEvent): Boolean {
        return event.x in 0f..view.width.toFloat() && event.y in 0f..view.height.toFloat()
    }
}
