package com.aurumtv.app.report

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiCaptureTourTest {
    @Test
    fun `tour starts on live tv every cold open and never self loops`() {
        assertTrue(UiCaptureTour.shouldStartTour("live-tv", running = false, doneThisProcess = false))
        assertFalse(UiCaptureTour.shouldStartTour("live-tv", running = true, doneThisProcess = false))
        assertFalse(UiCaptureTour.shouldStartTour("live-tv", running = false, doneThisProcess = true))
        assertFalse(UiCaptureTour.shouldStartTour("movies", running = false, doneThisProcess = false))
    }
}
