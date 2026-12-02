package com.aurumtv.app.ui

import com.aurumtv.app.report.ErrorReporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiMovementMonitorTest {

    @Test
    fun `matching movement produces no anomaly`() {
        assertNull(UiMovementMonitor.sidebarState("section-tap", false, false))
        assertNull(UiMovementMonitor.destination("LIVE", "LIVE"))
        assertNull(UiMovementMonitor.button("tap", "visible-enabled", "visible-enabled"))
    }

    @Test
    fun `sidebar button list navigation and screen anomalies are generated`() {
        val anomalies = listOfNotNull(
            UiMovementMonitor.sidebarState("list-focus-entry", true, false),
            UiMovementMonitor.destination("MOVIES", "LIVE"),
            UiMovementMonitor.button("focus", "visible-enabled", "not-focusable"),
            UiMovementMonitor.list("open", "valid-outcome", "missing-row"),
            UiMovementMonitor.screen("orientation", "landscape", "portrait"),
        )
        assertEquals(5, anomalies.size)
        assertTrue(anomalies.all { it.expected != it.actual })
    }

    @Test
    fun `focus click navigation transition and back anomalies`() {
        assertNotNull(UiMovementMonitor.focus("dpad-move", "focus-valid", "no-focus"))
        assertNotNull(UiMovementMonitor.click("touch", "click-valid", "click-disabled"))
        assertNotNull(
            UiMovementMonitor.navigation("back-return", "allowed", "SplashActivity"),
        )
        assertTrue(UiMovementMonitor.isTransitionAllowed("LiveTvActivity", "MoviesActivity"))
        assertTrue(UiMovementMonitor.isTransitionAllowed("MoviesActivity", "DetailActivity"))
        // Splash is launcher-only and no internal route starts it:
        // resuming it is entry/relaunch/task restore, even when the
        // retained intent no longer carries ACTION_MAIN.
        assertTrue(UiMovementMonitor.isTransitionAllowed("LiveTvActivity", "SplashActivity"))
        assertTrue(
            UiMovementMonitor.isTransitionAllowed(
                "AddListActivity", "SplashActivity", launcherEntry = true,
            ),
        )
        assertTrue(
            UiMovementMonitor.isTransitionAllowed(
                "AddListActivity", "SplashActivity", launcherEntry = false,
            ),
        )
        assertTrue(UiMovementMonitor.isBackReturnAllowed("DetailActivity", "MoviesActivity"))
        assertTrue(UiMovementMonitor.isBackReturnAllowed("PlayerActivity", "LiveTvActivity"))
        assertTrue(!UiMovementMonitor.isBackReturnAllowed("EqualizerActivity", "LiveTvActivity"))
        val dedup = UiAnomalyDedup(windowMs = 60_000)
        assertTrue(dedup.shouldReport("a", 1000))
        assertTrue(!dedup.shouldReport("a", 2000))
        assertTrue(dedup.shouldReport("b", 2000))
        assertTrue(dedup.shouldReport("a", 61_000))
    }

    @Test
    fun `persistent fault reported only after settle confirm resumed focused`() {
        // Real persistent portrait/focus loss still reports.
        assertTrue(
            UiMonitorPolicy.shouldReportPersistentFault(
                invalidAtSettle = true, invalidAtConfirm = true,
                activityResumed = true, windowFocused = true,
            ),
        )
        // Transient rotation/layout that settles valid: no report.
        assertTrue(
            !UiMonitorPolicy.shouldReportPersistentFault(
                invalidAtSettle = true, invalidAtConfirm = false,
                activityResumed = true, windowFocused = true,
            ),
        )
        // Not resumed or window not focused (dialog/keyboard): no report.
        assertTrue(
            !UiMonitorPolicy.shouldReportPersistentFault(
                invalidAtSettle = true, invalidAtConfirm = true,
                activityResumed = false, windowFocused = true,
            ),
        )
        assertTrue(
            !UiMonitorPolicy.shouldReportPersistentFault(
                invalidAtSettle = true, invalidAtConfirm = true,
                activityResumed = true, windowFocused = false,
            ),
        )
        // Focus recovery attempted only for invalid focus on a
        // resumed, window-focused screen.
        assertTrue(UiMonitorPolicy.shouldAttemptFocusRecovery(false, true, true))
        assertTrue(!UiMonitorPolicy.shouldAttemptFocusRecovery(true, true, true))
        assertTrue(!UiMonitorPolicy.shouldAttemptFocusRecovery(false, true, false))
    }

    @Test
    fun `report specs use dedicated types and generic fields only`() {
        val sidebar = ErrorReporter.uiMovementReportSpec(
            "LiveTvActivity", "sidebar", "sidebar-state-mismatch",
            "section-tap", "expanded", "collapsed",
        )
        val button = ErrorReporter.uiMovementReportSpec(
            "PlayerActivity", "button", "button-outcome-mismatch",
            "tap", "visible-enabled", "disabled",
        )
        assertEquals(ErrorReporter.TYPE_UI_RAIL, sidebar.type)
        assertEquals(ErrorReporter.TYPE_UI_BUTTON, button.type)
        assertEquals("expanded", sidebar.extra["expected"])
        assertEquals("collapsed", sidebar.extra["actual"])
        assertNotNull(sidebar.extra["featureId"])
        assertNotNull(sidebar.extra["controlId"])
        assertNotNull(sidebar.extra["eventTimeMs"])
        assertTrue(sidebar.extra.keys.none {
            it.contains("name", true) || it.contains("title", true) ||
                it.contains("search", true) || it.contains("input", true) ||
                it.contains("url", true)
        })
    }
}
