package com.aurumtv.app.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlHlsPlaylistParserFactoryTest {

    @Test
    fun `blocking and delta kept, partial segments stripped`() {
        val playlist = """
            #EXTM3U
            #EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=1.0,CAN-SKIP-UNTIL=12.0
            #EXT-X-PART-INF:PART-TARGET=0.5
            #EXT-X-SKIP:SKIPPED-SEGMENTS=3
            #EXTINF:2.0,
            seg1.ts
            #EXT-X-PART:DURATION=0.5,URI="part1.ts"
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="part2.ts"
            #EXT-X-PRELOAD-HINT:TYPE=KEY,URI="key.bin"
        """.trimIndent()
        val filtered = LlHlsPlaylistParserFactory.filterLlHlsPlaylist(playlist)
        assertTrue(filtered.contains("CAN-BLOCK-RELOAD=YES"))
        assertTrue(filtered.contains("CAN-SKIP-UNTIL=12.0"))
        assertTrue(filtered.contains("#EXT-X-SKIP:SKIPPED-SEGMENTS=3"))
        assertFalse(filtered.contains("PART-HOLD-BACK"))
        assertFalse(filtered.contains("#EXT-X-PART:"))
        assertFalse(filtered.contains("#EXT-X-PART-INF:"))
        assertFalse(filtered.contains("TYPE=PART"))
        assertTrue(filtered.contains("#EXT-X-PRELOAD-HINT:TYPE=KEY"))
        assertTrue(filtered.contains("seg1.ts"))
    }
}
