package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun `3002 on forced extensionless hls reinterprets once as unknown`() {
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            reinterpretedMimeKind(
                "http://host/live/123", true, PlaybackMimeKind.HLS, 3002,
            ),
        )
        assertNull(
            reinterpretedMimeKind(
                "http://host/live/index.m3u8", true, PlaybackMimeKind.HLS, 3002,
            ),
        )
    }

    @Test
    fun `container error on unknown live http reinterprets as hls`() {
        assertEquals(
            PlaybackMimeKind.HLS,
            reinterpretedMimeKind(
                "http://host/live/channel.ts", true, PlaybackMimeKind.UNKNOWN, 3003,
            ),
        )
        assertNull(
            reinterpretedMimeKind(
                "http://host/movie/file.mp4", false, PlaybackMimeKind.UNKNOWN, 3003,
            ),
        )
    }

    @Test
    fun `container error on extensionless vod http reinterprets as hls once`() {
        assertEquals(
            PlaybackMimeKind.HLS,
            reinterpretedMimeKind(
                "http://host/movie/12345", false, PlaybackMimeKind.UNKNOWN, 3003,
            ),
        )
        assertEquals(
            PlaybackMimeKind.HLS,
            reinterpretedMimeKind(
                "https://host/series/678?token=x", false, PlaybackMimeKind.UNKNOWN, 3001,
            ),
        )
        // Known progressive VOD / explicit progressive output: never.
        assertNull(
            reinterpretedMimeKind(
                "http://host/movie/file.mkv", false, PlaybackMimeKind.UNKNOWN, 3003,
            ),
        )
        assertNull(
            reinterpretedMimeKind(
                "http://host/get.php?output=ts", false, PlaybackMimeKind.UNKNOWN, 3003,
            ),
        )
        // Local files are never reinterpreted.
        assertNull(
            reinterpretedMimeKind(
                "file:///storage/movie/12345", false, PlaybackMimeKind.UNKNOWN, 3003,
            ),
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
    fun `remembered verdict beats url shape guess`() {
        MimeVerdictMemory.clearForTest()
        assertEquals(
            PlaybackMimeKind.HLS,
            initialMimeKind("http://host/live/123", true, null),
        )
        MimeVerdictMemory.remember("key1", PlaybackMimeKind.UNKNOWN)
        assertEquals(
            PlaybackMimeKind.UNKNOWN,
            initialMimeKind(
                "http://host/live/123", true,
                MimeVerdictMemory.recall("key1"),
            ),
        )
        MimeVerdictMemory.clearForTest()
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
