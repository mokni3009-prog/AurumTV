package com.aurumtv.app.player

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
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

    @Test
    fun `playlist prefix verdict`() {
        assertTrue(LlHlsPlaylistParserFactory.isHlsPlaylistText("#EXTM3U\n#EXTINF:2,"))
        assertTrue(LlHlsPlaylistParserFactory.isHlsPlaylistText("\uFEFF#EXTM3U"))
        assertFalse(LlHlsPlaylistParserFactory.isHlsPlaylistText("not a playlist"))
        assertFalse(
            LlHlsPlaylistParserFactory.isHlsPlaylistText(
                String(byteArrayOf(0x47, 0x40, 0x11, 0x10), Charsets.UTF_8),
            ),
        )
    }

    @Test
    fun `bounded read fails fast on binary body and caps playlist`() {
        val binary = ByteArray(100_000) { 0x47 }
        // Chunked like a network stream: fail-fast must abandon the
        // body after the first chunk, not consume it all.
        val chunked = object : java.io.InputStream() {
            private var pos = 0
            override fun read(): Int =
                if (pos < binary.size) binary[pos++].toInt() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= binary.size) return -1
                val n = minOf(len, 8192, binary.size - pos)
                System.arraycopy(binary, pos, b, off, n)
                pos += n
                return n
            }
        }
        val read = LlHlsPlaylistParserFactory.readBounded(chunked, 2_000_000)
        assertTrue(read.size < binary.size)
        val playlist = ("#EXTM3U\n" + "#EXTINF:2,\nseg.ts\n".repeat(1000))
            .toByteArray(Charsets.UTF_8)
        val capped = LlHlsPlaylistParserFactory.readBounded(
            ByteArrayInputStream(playlist), 1024,
        )
        assertEquals(1025, capped.size)
    }
}
