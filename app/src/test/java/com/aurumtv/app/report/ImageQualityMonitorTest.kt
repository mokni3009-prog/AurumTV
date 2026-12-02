package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageQualityMonitorTest {
    @Test
    fun `all 20 image specs audited exactly once`() {
        assertEquals((176..195).toSet(), ImageQualityMonitor.AUDIT.keys)
        // Final owner ruling: native fallback only for 186/192/194/195.
        assertEquals(
            20,
            ImageQualityMonitor.AUDIT.values.count {
                it == ImageQualityMonitor.AuditStatus.PARTIAL
            },
        )
        assertEquals(
            0,
            ImageQualityMonitor.AUDIT.values.count {
                it == ImageQualityMonitor.AuditStatus.CONFLICTING
            },
        )
        for (spec in listOf(186, 192, 194, 195)) {
            assertEquals(
                ImageQualityMonitor.AuditStatus.PARTIAL,
                ImageQualityMonitor.AUDIT[spec],
            )
        }
    }

    @Test
    fun `frame rate matching chooses same resolution multiple`() {
        val modes = listOf(
            ImageQualityMonitor.DisplayModeChoice(1920, 1080, 60f),
            ImageQualityMonitor.DisplayModeChoice(1920, 1080, 50f),
            ImageQualityMonitor.DisplayModeChoice(1280, 720, 25f),
        )
        assertEquals(
            1,
            ImageQualityMonitor.chooseDisplayModeIndex(modes, 1920, 1080, 25f),
        )
        assertEquals(
            -1,
            ImageQualityMonitor.chooseDisplayModeIndex(modes, 1920, 1080, 0f),
        )
    }

    @Test
    fun `display mode choice never picks a portrait mode`() {
        // 720x1600 portrait has the same area as 1600x720 landscape;
        // the landscape twin must win in both selectors.
        val modes = listOf(
            ImageQualityMonitor.DisplayModeChoice(720, 1600, 60f),
            ImageQualityMonitor.DisplayModeChoice(1600, 720, 60f),
        )
        assertEquals(1, ImageQualityMonitor.chooseFullHdModeIndex(modes))
        assertEquals(
            1,
            ImageQualityMonitor.chooseDisplayModeIndex(modes, 720, 1600, 30f),
        )
        // Portrait-only panels: no mode is requested at all.
        val portraitOnly = listOf(
            ImageQualityMonitor.DisplayModeChoice(720, 1600, 60f),
        )
        assertEquals(-1, ImageQualityMonitor.chooseFullHdModeIndex(portraitOnly))
        assertEquals(
            -1,
            ImageQualityMonitor.chooseDisplayModeIndex(
                portraitOnly, 720, 1600, 30f,
            ),
        )
        // Exact Full HD landscape wins; portrait Full HD does not.
        val fullHd = listOf(
            ImageQualityMonitor.DisplayModeChoice(1080, 1920, 120f),
            ImageQualityMonitor.DisplayModeChoice(1920, 1080, 60f),
        )
        assertEquals(1, ImageQualityMonitor.chooseFullHdModeIndex(fullHd))
    }
}
