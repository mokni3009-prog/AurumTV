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
            playbackMimeKind("http://host/get.php?output=ts", true),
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
}
