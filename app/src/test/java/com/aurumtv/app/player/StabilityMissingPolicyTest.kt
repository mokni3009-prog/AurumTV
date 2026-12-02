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
    fun `hls prefetch picks first variant and first segments`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000
            high/index.m3u8
        """.trimIndent()
        assertEquals("low/index.m3u8", StabilityMissingPolicy.hlsVariantUri(master))
        val media = """
            #EXTM3U
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            seg2.ts
            #EXTINF:4.0,
            seg3.ts
        """.trimIndent()
        assertEquals(
            listOf("seg1.ts", "seg2.ts"),
            StabilityMissingPolicy.hlsSegmentUris(media, 2),
        )
        assertEquals(emptyList<String>(), StabilityMissingPolicy.hlsSegmentUris(media, 0))
    }


}
