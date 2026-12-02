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
            "moqt://example.invalid/live",
            "hesp://example.invalid/live",
        )) {
            assertTrue(url, StabilityDecisionPolicy.isVlcFirst(url))
        }
        assertFalse(StabilityDecisionPolicy.isVlcFirst("https://example.invalid/live.m3u8"))
        // WebRTC retained but never attempted direct (ICE IP leak).
        assertFalse(StabilityDecisionPolicy.isVlcFirst("whep://example.invalid/live"))
        assertFalse(StabilityDecisionPolicy.isVlcFirst("webrtc://example.invalid/live"))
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
