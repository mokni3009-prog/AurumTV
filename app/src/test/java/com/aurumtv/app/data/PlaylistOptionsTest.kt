package com.aurumtv.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistOptionsTest {
    @Test fun `asis keeps link verbatim`() {
        val url = "http://example.com/live/1.ts?output=ts"
        assertEquals(url, PlaylistOptions.applyFormat(url, "asis"))
        assertEquals(url, PlaylistOptions.applyFormat(url, null))
        assertEquals(url, PlaylistOptions.applyFormat(url, "invalid"))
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
