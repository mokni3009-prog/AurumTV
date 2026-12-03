package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticRetryPolicyTest {
    @Test
    fun `only transient network 429 and 5xx retry`() {
        assertTrue(AutomaticRetryPolicy.isRetryable(PlaybackError.TransientNetwork()))
        assertTrue(AutomaticRetryPolicy.isRetryable(PlaybackError.RateLimit429()))
        assertTrue(AutomaticRetryPolicy.isRetryable(PlaybackError.Server5xx(502)))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.ProviderRefusal884()))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.Permanent4xx(404)))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.Decoder()))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.Drm()))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.SourceDead()))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.BehindLiveWindow()))
        assertFalse(AutomaticRetryPolicy.isRetryable(PlaybackError.Unknown()))
    }

    @Test
    fun `budget is five attempts total and thirty seconds`() {
        assertEquals(1_000L, AutomaticRetryPolicy.delayBeforeRetryMs(1, 0L, 0.5))
        assertEquals(2_000L, AutomaticRetryPolicy.delayBeforeRetryMs(2, 0L, 0.5))
        assertEquals(4_000L, AutomaticRetryPolicy.delayBeforeRetryMs(3, 0L, 0.5))
        assertEquals(8_000L, AutomaticRetryPolicy.delayBeforeRetryMs(4, 0L, 0.5))
        assertNull(AutomaticRetryPolicy.delayBeforeRetryMs(5, 0L, 0.5))
        assertNull(AutomaticRetryPolicy.delayBeforeRetryMs(1, 30_000L, 0.5))
    }

    @Test
    fun `jitter stays within twenty percent and window cap`() {
        assertEquals(800L, AutomaticRetryPolicy.delayBeforeRetryMs(1, 0L, 0.0))
        assertEquals(1_200L, AutomaticRetryPolicy.delayBeforeRetryMs(1, 0L, 1.0))
        assertEquals(500L, AutomaticRetryPolicy.delayBeforeRetryMs(4, 29_500L, 1.0))
    }
}
