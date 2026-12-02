package com.aurumtv.app.ui

import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator

/**
 * Focus zoom (navigation plan §2, dpad-control): the focused element
 * scales to 1.05–1.10 with a 120 ms animation and a small elevation.
 * The gold gradient + glow itself comes from the focused-state
 * drawables; this adds only the motion.
 */
object FocusFx {

    private const val SCALE_FOCUSED = 1.07f
    private const val SCALE_NORMAL = 1f
    private const val ELEVATION_FOCUSED_DP = 8f

    fun attach(view: View, scale: Float = SCALE_FOCUSED) {
        view.setOnFocusChangeListener { v, focused -> apply(v, focused, scale) }
    }

    /**
     * For rows that need their own focus listener: Android views have a
     * single listener slot, so adapters call this from theirs instead
     * of [attach] (which their listener would silently replace).
     */
    fun apply(view: View, focused: Boolean, scale: Float = SCALE_FOCUSED) {
        val density = view.resources.displayMetrics.density
        view.animate()
            .scaleX(if (focused) scale else SCALE_NORMAL)
            .scaleY(if (focused) scale else SCALE_NORMAL)
            .setDuration(UiConstants.FOCUS_ANIM_MS)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .start()
        view.elevation = if (focused) ELEVATION_FOCUSED_DP * density else 0f
    }
}
