package com.aurumtv.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistOptionsTest {
    @Test fun `asis keeps link verbatim`() {
        val url = "http://example.com/live/1.ts?output=ts"
        assertEquals(url, PlaylistOptions.applyFormat(url, "asis"))
    }
    @Test fun `m3u8 is the default format`() {
        // Owner 2026-12-03: unset/invalid format means m3u8 automatically.
        assertEquals("m3u8", PlaylistOptions.normalizeFormat(null))
        assertEquals("m3u8", PlaylistOptions.normalizeFormat("invalid"))
        assertEquals(
            "http://example.com/get.php?output=m3u8",
            PlaylistOptions.applyFormat("http://example.com/get.php?output=ts", null),
        )
        assertEquals(
            "http://example.com/live/1.m3u8",
            PlaylistOptions.applyFormat("http://example.com/live/1.ts", null),
        )
        // No selectable pattern: link stays exactly as-is.
        assertEquals(
            "http://example.com/live/1",
            PlaylistOptions.applyFormat("http://example.com/live/1", null),
        )
    }
    @Test fun `format rewrites output parameter`() {
        assertEquals(
            "http://example.com/get.php?output=m3u8",
            PlaylistOptions.applyFormat("http://example.com/get.php?output=ts", "m3u8"),
        )
    }
    @Test fun `format swaps extension only`() {
        assertEquals(
            "http://example.com/live/1.m3u8",
            PlaylistOptions.applyFormat("http://example.com/live/1.ts", "m3u8"),
        )
        assertEquals(
            "http://example.com/live/1",
            PlaylistOptions.applyFormat("http://example.com/live/1", "ts"),
        )
    }
    @Test fun `user agent default and custom`() {
        assertTrue(PlaylistOptions.effectiveUserAgent(null).startsWith("VLC/"))
        assertTrue(PlaylistOptions.effectiveUserAgent("  ").startsWith("VLC/"))
        assertEquals("Custom/1.0", PlaylistOptions.effectiveUserAgent(" Custom/1.0 "))
    }
}
