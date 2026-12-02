package com.aurumtv.app.report

import com.aurumtv.app.player.shouldReportSurfaceDestroyed
import com.aurumtv.app.ui.UiMovementMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FixBatchPolicyTest {

    @Test
    fun `screenshot attaches only from reporting current activity`() {
        assertTrue(DevErrorScreenshot.shouldAttach("MoviesActivity", "MoviesActivity", true))
        // Later Live TV frame for a Movies report: never attach.
        assertFalse(DevErrorScreenshot.shouldAttach("MoviesActivity", "LiveTvActivity", true))
        assertFalse(DevErrorScreenshot.shouldAttach("MoviesActivity", "MoviesActivity", false))
        assertFalse(DevErrorScreenshot.shouldAttach("MoviesActivity", null, true))
        assertTrue(DevErrorScreenshot.shouldAttach(null, "PlayerActivity", true))
    }

    @Test
    fun `aggregate status carries counts and generic ids only`() {
        val extra = LiveStabilityProbe.aggregateExtra("EXO", 1234L)
        assertEquals("EXO", extra["engine"])
        assertEquals("partial-aggregate", extra["status"])
        val counted = listOf(
            "partialCount", "serverContractCount", "conflictingCount",
        ).sumOf { extra[it]!!.toInt() }
        assertTrue(counted > 0)
        assertTrue(extra.keys.none {
            it.contains("url", true) || it.contains("name", true) ||
                it.contains("title", true)
        })
        // Informational type, never playback-error.
        assertEquals("stability-status", ErrorReporter.TYPE_STABILITY_STATUS)
        assertEquals("image-quality", ErrorReporter.TYPE_IMAGE_QUALITY)
    }

    @Test
    fun `back expectation expires and internal back is invalid`() {
        assertTrue(UiMovementMonitor.backExpectationValid("LiveTvActivity", true, 500))
        // Internal layer close: activity not finishing.
        assertFalse(UiMovementMonitor.backExpectationValid("LiveTvActivity", false, 500))
        // Stale expectation must not poison forward navigation.
        assertFalse(UiMovementMonitor.backExpectationValid("LiveTvActivity", true, 5_000))
        assertFalse(UiMovementMonitor.backExpectationValid(null, true, 100))
        // Real wrong return still detectable.
        assertFalse(UiMovementMonitor.isBackReturnAllowed("LiveTvActivity", "PlayerActivity"))
        assertTrue(UiMovementMonitor.isTransitionAllowed("LiveTvActivity", "PlayerActivity"))
    }

    @Test
    fun `vlc intentional detach never reports genuine loss does`() {
        assertFalse(shouldReportSurfaceDestroyed(true, false, true, true))
        assertFalse(shouldReportSurfaceDestroyed(false, true, true, true))
        assertFalse(shouldReportSurfaceDestroyed(false, false, false, true))
        assertFalse(shouldReportSurfaceDestroyed(false, false, true, false))
        assertTrue(shouldReportSurfaceDestroyed(false, false, true, true))
    }
}
