package com.aurumtv.app.player

import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Automatic retry in the SAME user-selected player (owner
 * 2026-12-03, reversing the 2026-12-02 deletion; Groq answer 8).
 *
 * One controller-level policy for mpv/VLC/ExoPlayer so engine-internal
 * load retry cannot multiply attempts. Budget: 5 attempts total
 * including the first, 30 s retry window, exponential backoff
 * 1/2/4/8 s with +/-20% jitter. HTTP 884/885 and every permanent
 * refusal never retry. No engine switching, no alternate source.
 */
internal object AutomaticRetryPolicy {
    const val MAX_ATTEMPTS: Int = 5
    const val MAX_RETRY_WINDOW_MS: Long = 30_000L
    const val BASE_DELAY_MS: Long = 1_000L

    fun isRetryable(error: PlaybackError): Boolean = when (error) {
        is PlaybackError.TransientNetwork,
        is PlaybackError.RateLimit429,
        is PlaybackError.Server5xx -> true
        else -> false
    }

    /**
     * Delay before retry number [retryIndex] (1 = first retry), or
     * null when the attempt/time budget is spent. [randomUnit] is
     * injectable for deterministic tests; production passes a random
     * value in [0,1).
     */
    fun delayBeforeRetryMs(
        retryIndex: Int,
        elapsedRetryWindowMs: Long,
        randomUnit: Double = Random.nextDouble(),
    ): Long? {
        if (retryIndex < 1 || retryIndex >= MAX_ATTEMPTS) return null
        if (elapsedRetryWindowMs >= MAX_RETRY_WINDOW_MS) return null
        val exponential = BASE_DELAY_MS shl (retryIndex - 1)
        val jitterFactor = 0.8 + randomUnit.coerceIn(0.0, 1.0) * 0.4
        val delay = (exponential * jitterFactor).roundToLong()
        val remaining = MAX_RETRY_WINDOW_MS - elapsedRetryWindowMs
        return delay.coerceAtMost(remaining).coerceAtLeast(1L)
    }
}
