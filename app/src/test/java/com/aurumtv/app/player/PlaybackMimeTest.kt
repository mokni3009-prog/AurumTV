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
}
