package com.aurumtv.app.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.WeakHashMap

/**
 * 500 ms touch long-press (navigation plan §0 rule 8).
 *
 * One state per view: rebinding/recycling a RecyclerView row cancels
 * any pending press from the previous bind. A normal tap or second tap
 * can therefore never inherit a stale runnable and open management.
 * D-pad long-press is routed separately by [AurumActivity].
 */
object LongPressHelper {

    private class State(
        val handler: Handler,
        var runnable: Runnable? = null,
        var downAtMs: Long = 0L,
        var fired: Boolean = false,
    )

    private val states = WeakHashMap<View, State>()

    fun attach(view: View, onLongPress: () -> Unit) {
        cancel(view)
        val state = State(Handler(Looper.getMainLooper()))
        states[view] = state
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    state.fired = false
                    state.downAtMs = SystemClock.elapsedRealtime()
                    state.runnable?.let { state.handler.removeCallbacks(it) }
                    val runnable = Runnable {
                        if (states[view] === state &&
                            SystemClock.elapsedRealtime() - state.downAtMs >=
                            UiConstants.LONG_PRESS_MS
                        ) {
                            state.fired = true
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            onLongPress()
                        }
                    }
                    state.runnable = runnable
                    state.handler.postDelayed(runnable, UiConstants.LONG_PRESS_MS)
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    state.runnable?.let { state.handler.removeCallbacks(it) }
                    state.runnable = null
                    val consume = state.fired
                    state.fired = false
                    consume
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isInside(view, event)) {
                        state.runnable?.let { state.handler.removeCallbacks(it) }
                        state.runnable = null
                    }
                    false
                }
                else -> false
            }
        }
    }

    fun cancel(view: View) {
        val state = states.remove(view) ?: return
        state.runnable?.let { state.handler.removeCallbacks(it) }
        state.runnable = null
        state.fired = false
    }

    private fun isInside(view: View, event: MotionEvent): Boolean {
        return event.x in 0f..view.width.toFloat() && event.y in 0f..view.height.toFloat()
    }
}
