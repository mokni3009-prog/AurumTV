package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityMissingPolicyTest {

    @Test
    fun `adjacent preload and metered gate`() {
        assertEquals(listOf(1, 3), StabilityMissingPolicy.adjacentIndices(2, 5))
        assertEquals(listOf(1), StabilityMissingPolicy.adjacentIndices(0, 5))
        assertFalse(StabilityMissingPolicy.prefetchAllowed(metered = true, lowMemory = false))
        assertTrue(StabilityMissingPolicy.prefetchAllowed(metered = false, lowMemory = false))
        assertEquals(0, StabilityMissingPolicy.segmentPrefetchCount(30_000, metered = true))
        assertEquals(3, StabilityMissingPolicy.segmentPrefetchCount(30_000, metered = false))
        assertEquals(1, StabilityMissingPolicy.segmentPrefetchCount(5_000, metered = false))
    }

    @Test
    fun `cdn probe fastest usable and 884 never usable`() {
        val results = listOf(
            StabilityMissingPolicy.ProbeResult(0, 884, 10),
            StabilityMissingPolicy.ProbeResult(1, 200, 300),
            StabilityMissingPolicy.ProbeResult(2, 206, 100),
        )
        assertEquals(2, StabilityMissingPolicy.fastestProbe(results)?.index)
        assertNull(
            StabilityMissingPolicy.fastestProbe(
                listOf(StabilityMissingPolicy.ProbeResult(0, 884, 1)),
            ),
        )
    }

    @Test
    fun `alternate classification and authority rewrite`() {
        assertEquals(
            StabilityMissingPolicy.AlternateKind.HLS,
            StabilityMissingPolicy.alternateKind(
                "https://a.example/live.ts", "https://b.example/live.m3u8",
            ),
        )
        assertEquals(
            StabilityMissingPolicy.AlternateKind.TS,
            StabilityMissingPolicy.alternateKind(
                "https://a.example/live.m3u8", "https://a.example/live.ts",
            ),
        )
        assertEquals(
            "https://b.example/live.m3u8?x=1",
            StabilityMissingPolicy.rewriteAuthority(
                "https://a.example/live.m3u8?x=1", "https://b.example/other",
            ),
        )
        assertNull(
            StabilityMissingPolicy.rewriteAuthority("file:///x", "https://b.example/y"),
        )
    }

    @Test
    fun `hls feature detection steering interstitial pdt keys`() {
        val playlist = """
            #EXTM3U
            #EXT-X-CONTENT-STEERING:SERVER-URI="steer.json",PATHWAY-ID="a"
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-KEY:METHOD=AES-128,URI="k1.bin"
            #EXT-X-PROGRAM-DATE-TIME:2026-12-02T15:00:00.000Z
            #EXTINF:2.0,
            seg1.ts
            #EXT-X-KEY:METHOD=AES-128,URI="k2.bin"
            #EXT-X-DATERANGE:ID="ad1",CLASS="com.apple.hls.interstitial",START-DATE="2026-12-02T15:01:00.000Z"
            #EXT-X-PRELOAD-HINT:TYPE=KEY,URI="k3.bin"
            #EXTINF:2.0,
            seg2.ts
        """.trimIndent()
        val features = StabilityMissingPolicy.detectHlsFeatures(playlist)
        assertTrue(features.contentSteering)
        assertTrue(features.interstitials)
        assertTrue(features.programDateTime)
        assertTrue(features.aes128)
        assertTrue(features.keyRotation)
        assertTrue(features.keyPreloadHint)
        assertEquals(42L, features.mediaSequence)
        assertEquals(2, features.segmentCount)
    }

    @Test
    fun `live edge drift resync drm and aligned origins`() {
        assertEquals(
            8_000L,
            StabilityMissingPolicy.liveEdgeDriftMs(10_000, 2_000, 20_000, 0),
        )
        assertTrue(StabilityMissingPolicy.shouldResyncLiveEdge(true, 30_000, 10_000))
        assertFalse(StabilityMissingPolicy.shouldResyncLiveEdge(false, 30_000, 10_000))
        assertTrue(StabilityMissingPolicy.shouldPreRenewLicense(30_000, 600_000))
        assertFalse(StabilityMissingPolicy.shouldPreRenewLicense(300_000, 600_000))
        assertTrue(StabilityMissingPolicy.drmRecoveryAllowed(1, permanent = false))
        assertFalse(StabilityMissingPolicy.drmRecoveryAllowed(2, permanent = false))
        assertTrue(
            StabilityMissingPolicy.originsAligned(42, 43, 10_000, 11_000),
        )
        assertFalse(
            StabilityMissingPolicy.originsAligned(42, 50, 10_000, 20_000),
        )
    }
}
