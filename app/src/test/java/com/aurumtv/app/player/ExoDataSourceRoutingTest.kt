package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ExoDataSourceRoutingTest {

    @Test
    fun `live hls manifest bypasses disk cache, segments may cache`() {
        assertEquals(
            ExoDataSourceRoute.UPSTREAM,
            exoDataSourceRoute(
                isManifest = true, isLive = true, isHls = true,
                cacheEnabled = true,
            ),
        )
        assertEquals(
            ExoDataSourceRoute.CACHE,
            exoDataSourceRoute(
                isManifest = false, isLive = true, isHls = true,
                cacheEnabled = true,
            ),
        )
    }

    @Test
    fun `non-hls live bypasses cache and vod may cache`() {
        assertEquals(
            ExoDataSourceRoute.UPSTREAM,
            exoDataSourceRoute(
                isManifest = false, isLive = true, isHls = false,
                cacheEnabled = true,
            ),
        )
        assertEquals(
            ExoDataSourceRoute.CACHE,
            exoDataSourceRoute(
                isManifest = false, isLive = false, isHls = false,
                cacheEnabled = true,
            ),
        )
        assertEquals(
            ExoDataSourceRoute.UPSTREAM,
            exoDataSourceRoute(
                isManifest = false, isLive = false, isHls = true,
                cacheEnabled = false,
            ),
        )
    }

    @Test
    fun `live cache keys are session and generation scoped`() {
        val first = exoCacheKeyMaterial("segment", true, "session-a", 1L)
        assertNotEquals(
            first,
            exoCacheKeyMaterial("segment", true, "session-b", 1L),
        )
        assertNotEquals(
            first,
            exoCacheKeyMaterial("segment", true, "session-a", 2L),
        )
        assertEquals(
            "segment",
            exoCacheKeyMaterial("segment", false, "session-a", 1L),
        )
    }
}
