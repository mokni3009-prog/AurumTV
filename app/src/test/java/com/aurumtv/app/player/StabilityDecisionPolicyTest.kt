package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityDecisionPolicyTest {
    @Test
    fun `contribution and interactive protocols route VLC first`() {
        for (url in listOf(
            "rtmp://example.invalid/live",
            "srt://example.invalid:9000",
            "whep://example.invalid/live",
            "moqt://example.invalid/live",
            "hesp://example.invalid/live",
        )) {
            assertTrue(url, StabilityDecisionPolicy.isVlcFirst(url))
        }
        assertFalse(StabilityDecisionPolicy.isVlcFirst("https://example.invalid/live.m3u8"))
        assertEquals(
            StabilityDecisionPolicy.Protocol.HTTP,
            StabilityDecisionPolicy.protocolOf("https://example.invalid/live.ts"),
        )
    }

    @Test
    fun `tunnelling never bypasses boost or subtitles`() {
        assertTrue(StabilityDecisionPolicy.tunnellingAllowed(true, 100, false))
        assertFalse(StabilityDecisionPolicy.tunnellingAllowed(true, 101, false))
        assertFalse(StabilityDecisionPolicy.tunnellingAllowed(true, 100, true))
        assertFalse(StabilityDecisionPolicy.tunnellingAllowed(false, 100, false))
    }

    @Test
    fun `disjoint fill requires healthy unmetered buffer`() {
        assertTrue(StabilityDecisionPolicy.disjointFillAllowed(8_000, false, false))
        assertFalse(StabilityDecisionPolicy.disjointFillAllowed(7_999, false, false))
        assertFalse(StabilityDecisionPolicy.disjointFillAllowed(20_000, true, false))
        assertFalse(StabilityDecisionPolicy.disjointFillAllowed(20_000, false, true))
    }

    @Test
    fun `first frame deadline extends only on recent progress`() {
        assertEquals(10_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(true, 9_000, -1))
        assertEquals(10_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(true, 10_000, -1))
        assertEquals(15_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(true, 10_000, 9_500))
        assertEquals(20_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(true, 18_000, 17_500))
        assertEquals(15_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(false, 15_000, -1))
        assertEquals(30_000L, StabilityDecisionPolicy.firstFrameDeadlineMs(false, 28_000, 27_500))
    }

    @Test
    fun `vvc mime is recognised and not excluded`() {
        assertTrue(StabilityDecisionPolicy.isVvcMime("video/vvc"))
        assertTrue(StabilityDecisionPolicy.isVvcMime("video/h266"))
        assertFalse(StabilityDecisionPolicy.isVvcMime("video/hevc"))
    }
}
