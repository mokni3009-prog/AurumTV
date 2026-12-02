package com.aurumtv.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Splash routing regressions (owner report 2026-12-02): from the
 * first loading screen the app went directly to channels because
 * rows left by a failed import were treated as a complete library.
 */
class SplashRoutingTest {

    private fun state(enabled: Boolean = true, lastImportAt: Long?, rows: Int) =
        SplashRouting.ProfileContentState(enabled, lastImportAt, rows)

    @Test
    fun `rows with null lastImportAt route to AddList`() {
        assertFalse(SplashRouting.shouldOpenLiveTv(listOf(state(lastImportAt = null, rows = 10))))
    }

    @Test
    fun `rows with successful verified import route to Live`() {
        assertTrue(SplashRouting.shouldOpenLiveTv(listOf(state(lastImportAt = 123L, rows = 10))))
    }

    @Test
    fun `no rows route to AddList`() {
        assertFalse(SplashRouting.shouldOpenLiveTv(emptyList()))
        assertFalse(SplashRouting.shouldOpenLiveTv(listOf(state(lastImportAt = 123L, rows = 0))))
        assertFalse(SplashRouting.shouldOpenLiveTv(listOf(state(lastImportAt = null, rows = 0))))
    }

    @Test
    fun `mixed profiles open Live only for verified enabled content`() {
        // Unverified rows + verified-but-empty profile: still AddList.
        assertFalse(
            SplashRouting.shouldOpenLiveTv(
                listOf(
                    state(lastImportAt = null, rows = 500),
                    state(lastImportAt = 123L, rows = 0),
                ),
            ),
        )
        // Unverified rows do not block a genuinely verified library.
        assertTrue(
            SplashRouting.shouldOpenLiveTv(
                listOf(
                    state(lastImportAt = null, rows = 500),
                    state(lastImportAt = 123L, rows = 5),
                ),
            ),
        )
        // A disabled verified library does not open Live TV.
        assertFalse(
            SplashRouting.shouldOpenLiveTv(
                listOf(state(enabled = false, lastImportAt = 123L, rows = 500)),
            ),
        )
    }

    @Test
    fun `content visibility requires enabled and verified`() {
        fun profile(enabled: Boolean, lastImportAt: Long?) = ProfileEntity(
            id = "p",
            name = "List",
            sourceType = SourceType.LINK_M3U,
            sourceRef = "http://example.invalid/list.m3u",
            enabled = enabled,
            createdAt = 1L,
            lastImportAt = lastImportAt,
        )
        assertFalse(SplashRouting.isVerifiedActive(profile(enabled = true, lastImportAt = null)))
        assertFalse(SplashRouting.isVerifiedActive(profile(enabled = false, lastImportAt = 123L)))
        assertTrue(SplashRouting.isVerifiedActive(profile(enabled = true, lastImportAt = 123L)))
    }
}
