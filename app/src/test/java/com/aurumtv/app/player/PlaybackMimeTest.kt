package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackMimeTest {

    @Test
    fun `manifest extensions route to hls and dash`() {
        assertEquals(
            PlaybackMimeKind.HLS,
            playbackMimeKind("https://host/live/index.m3u8?token=x", true),
        )
        assertEquals(
            PlaybackMimeKind.DASH,
            playbackMimeKind("https://host/live/manifest.mpd", true),
        )
    }

    @Test
    fun `extensionless live http routes to hls, progressive stays unknown`() {
        assertEquals(
            PlaybackMimeKind.HLS,
            playbackMimeKind("http://host/live/123", true),
        )
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            playbackMimeKind("http://host/live/channel.ts", true),
        )
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            playbackMimeKind("http://host/movie/file.mp4", false),
        )
    }

    @Test
    fun `explicit progressive output query routes unknown not hls`() {
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            playbackMimeKind("http://host/get.php?output=ts", true),
        )
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            playbackMimeKind("http://host/get.php?type=mpegts", true),
        )
        assertEquals(
            PlaybackMimeKind.HLS,
            playbackMimeKind("http://host/get.php?output=m3u8", true),
        )
    }

    @Test
    fun `extension class is generic category only`() {
        assertEquals("manifest", extensionClass("https://host/live/index.m3u8?x=1"))
        assertEquals("manifest", extensionClass("https://host/live/manifest.mpd"))
        assertEquals("progressive", extensionClass("http://host/movie/file.mkv"))
        assertEquals("progressive", extensionClass("http://host/movie/file.mp4?x=1"))
        assertEquals("none", extensionClass("http://host/movie/12345"))
        assertEquals("other", extensionClass("http://host/movie/file.xyz"))
    }
}
