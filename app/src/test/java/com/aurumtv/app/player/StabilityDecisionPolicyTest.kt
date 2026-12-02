package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityDecisionPolicyTest {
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
    fun `surface wait before recovery prepare is bounded`() {
        assertEquals(10_000L, StabilityDecisionPolicy.surfaceWaitDeadlineMs(true))
        assertEquals(15_000L, StabilityDecisionPolicy.surfaceWaitDeadlineMs(false))
    }

    @Test
    fun `manifest parser load errors are terminal, segment parse retries`() {
        // Media3 C.DATA_TYPE_MEDIA = 1, MANIFEST = 4.
        assertTrue(StabilityDecisionPolicy.isTerminalLoadError("ParserException", 4))
        assertTrue(StabilityDecisionPolicy.isTerminalLoadError("PlaylistParserException", 4))
        assertTrue(
            StabilityDecisionPolicy.isTerminalLoadError(
                "UnrecognizedInputFormatException", 1,
            ),
        )
        assertFalse(StabilityDecisionPolicy.isTerminalLoadError("ParserException", 1))
        assertFalse(StabilityDecisionPolicy.isTerminalLoadError("IOException", 4))
    }

    @Test
    fun `vvc mime is recognised and not excluded`() {
        assertTrue(StabilityDecisionPolicy.isVvcMime("video/vvc"))
        assertTrue(StabilityDecisionPolicy.isVvcMime("video/h266"))
        assertFalse(StabilityDecisionPolicy.isVvcMime("video/hevc"))
    }

    @Test
    fun `progressive parser load error terminal, hls segment retries`() {
        assertTrue(
            StabilityDecisionPolicy.isTerminalLoadError(
                "ParserException", 1, PlaybackMimeKind.UNKNOWN,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.isTerminalLoadError(
                "ParserException", 1, PlaybackMimeKind.HLS,
            ),
        )
    }

    @Test
    fun `decoder fallback cap gated to adaptive known size above cap`() {
        // Field defect: unknown codec 0x0 progressive must not cap/retry.
        assertEquals(
            null,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.UNKNOWN, 0, 0, 0,
            ),
        )
        assertEquals(
            null,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.HLS, 0, 0, 0,
            ),
        )
        assertEquals(
            null,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.HLS, 1920, 1080, 0,
            ),
        )
        assertEquals(
            1920 to 1080,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.HLS, 3840, 2160, 0,
            ),
        )
        assertEquals(
            1280 to 720,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.HLS, 3840, 2160, 1,
            ),
        )
        assertEquals(
            null,
            StabilityDecisionPolicy.decoderFallbackCap(
                PlaybackMimeKind.HLS, 3840, 2160, 2,
            ),
        )
    }

    @Test
    fun `vlc live eof recovers once then source dead, vod ends`() {
        assertEquals(
            StabilityDecisionPolicy.VlcLiveEof.RECOVER_ONCE,
            StabilityDecisionPolicy.vlcLiveEof(true, 0),
        )
        assertEquals(
            StabilityDecisionPolicy.VlcLiveEof.SOURCE_DEAD,
            StabilityDecisionPolicy.vlcLiveEof(true, 1),
        )
        assertEquals(
            StabilityDecisionPolicy.VlcLiveEof.ENDED,
            StabilityDecisionPolicy.vlcLiveEof(false, 0),
        )
    }

    @Test
    fun `no rendered frame reports only active attached attempt`() {
        assertTrue(
            StabilityDecisionPolicy.shouldReportNoRenderedFrame(
                attemptStillActive = true,
                surfaceAttached = true,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReportNoRenderedFrame(
                attemptStillActive = false,
                surfaceAttached = true,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReportNoRenderedFrame(
                attemptStillActive = true,
                surfaceAttached = false,
            ),
        )
    }

    @Test
    fun `vlc vout reattach is bounded to signalled missing vout`() {
        assertTrue(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = true,
                voutCount = 0,
                videoLayoutReady = false,
                surfaceValid = true,
                alreadyReattached = false,
                released = false,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = true,
                voutCount = 1,
                videoLayoutReady = true,
                surfaceValid = true,
                alreadyReattached = false,
                released = false,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = true,
                voutCount = 0,
                videoLayoutReady = false,
                surfaceValid = true,
                alreadyReattached = true,
                released = false,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = false,
                voutCount = 0,
                videoLayoutReady = false,
                surfaceValid = true,
                alreadyReattached = false,
                released = false,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = true,
                voutCount = 0,
                videoLayoutReady = false,
                surfaceValid = false,
                alreadyReattached = false,
                released = false,
            ),
        )
        assertFalse(
            StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = true,
                voutCount = 0,
                videoLayoutReady = false,
                surfaceValid = true,
                alreadyReattached = false,
                released = true,
            ),
        )
    }

    @Test
    fun `giveup chain lists every attempt in order`() {
        assertEquals(
            "EXO:Decoder>VLC:SourceDead",
            StabilityDecisionPolicy.formatGiveUpChain(
                listOf("EXO" to "Decoder", "VLC" to "SourceDead"),
            ),
        )
        assertEquals(
            "none",
            StabilityDecisionPolicy.formatGiveUpChain(emptyList()),
        )
    }
}
