package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageQualityMonitorTest {
    @Test
    fun `all 20 image specs audited exactly once`() {
        assertEquals((176..195).toSet(), ImageQualityMonitor.AUDIT.keys)
        // Final owner ruling: native fallback only for 186/192/194/195.
        // 179/181 removed with Traitement d'image (owner 2026-12-02).
        assertEquals(
            18,
            ImageQualityMonitor.AUDIT.values.count {
                it == ImageQualityMonitor.AuditStatus.PARTIAL
            },
        )
        assertEquals(
            2,
            ImageQualityMonitor.AUDIT.values.count {
                it == ImageQualityMonitor.AuditStatus.REMOVED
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
    fun `display mode choice never picks a portrait mode`() {
        // 720x1600 portrait has the same area as 1600x720 landscape;
        // the landscape twin must win.
        val modes = listOf(
            ImageQualityMonitor.DisplayModeChoice(720, 1600, 60f),
            ImageQualityMonitor.DisplayModeChoice(1600, 720, 60f),
        )
        assertEquals(1, ImageQualityMonitor.chooseFullHdModeIndex(modes))
        // Portrait-only panels: no mode is requested at all.
        val portraitOnly = listOf(
            ImageQualityMonitor.DisplayModeChoice(720, 1600, 60f),
        )
        assertEquals(-1, ImageQualityMonitor.chooseFullHdModeIndex(portraitOnly))
        // Exact Full HD landscape wins; portrait Full HD does not.
        val fullHd = listOf(
            ImageQualityMonitor.DisplayModeChoice(1080, 1920, 120f),
            ImageQualityMonitor.DisplayModeChoice(1920, 1080, 60f),
        )
        assertEquals(1, ImageQualityMonitor.chooseFullHdModeIndex(fullHd))
    }
}
