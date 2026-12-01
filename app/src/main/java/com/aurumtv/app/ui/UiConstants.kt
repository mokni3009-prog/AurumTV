package com.aurumtv.app.ui

/**
 * Timing constants — prototype v47 + navigation plan v2.0.
 * Splash ~2.2 s, controls auto-hide 3 s, long-press 500 ms,
 * double-BACK window 2 s, focus move 120 ms, player fade 350 ms.
 */
object UiConstants {
    const val SPLASH_MS: Long = 2200L
    const val CONTROLS_HIDE_MS: Long = 3000L
    const val LONG_PRESS_MS: Long = 500L
    const val DOUBLE_BACK_MS: Long = 2000L
    const val FOCUS_ANIM_MS: Long = 120L
    const val PLAYER_FADE_MS: Long = 350L
    const val DIGIT_TIMEOUT_MS: Long = 1500L
    const val TOAST_MS: Long = 2500L

    /** Player centre gap (prototype .player-center gap: 56px). */
    const val PLAYER_CENTER_GAP_DP: Int = 56

    /** Management window width: 50% of the screen (decision 41). */
    const val MGMT_WIDTH_FRACTION: Float = 0.5f

    /** Max profiles (plan §13-ز / §15-أ). */
    const val MAX_PROFILES: Int = 10

    /** Equalizer: 10 bands, 31 Hz – 16 kHz, −12..+12 dB (prototype). */
    const val EQ_MIN_DB: Float = -12f
    const val EQ_MAX_DB: Float = 12f
    const val EQ_STEP_DB: Float = 0.5f
}
