package com.aurumtv.app.player

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogSupervisorTest {

    @Test
    fun `ui hidden trim is normal lifecycle, not a watchdog defect`() {
        assertFalse(
            WatchdogSupervisor.isReportableTrimLevel(
                ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ),
        )
        assertTrue(
            WatchdogSupervisor.isReportableTrimLevel(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ),
        )
        assertFalse(
            WatchdogSupervisor.isReportableTrimLevel(
                ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ),
        )
        assertFalse(
            WatchdogSupervisor.isReportableTrimLevel(
                ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ),
        )
    }
}
