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
        assertTrue(sidebar.extra.keys.none {
            it.contains("name", true) || it.contains("title", true) ||
                it.contains("search", true) || it.contains("input", true) ||
                it.contains("url", true)
        })
    }
}
