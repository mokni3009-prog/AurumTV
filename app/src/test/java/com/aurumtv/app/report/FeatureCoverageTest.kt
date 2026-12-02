package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureCoverageTest {
    @Test fun inventoryCounts() {
        assertEquals(41, FeatureCoverage.SETTINGS.size)
        assertEquals(218, FeatureCoverage.STABILITY.size)
        assertEquals(20, FeatureCoverage.QUALITY.size)
        assertEquals(14, FeatureCoverage.LIVE.size)
        assertEquals(
            FeatureCoverage.ALL.size,
            FeatureCoverage.ALL.map { it.id }.toSet().size,
        )
    }

    @Test fun everyEntryHasDetector() {
        assertTrue(FeatureCoverage.ALL.all { it.detector.isNotBlank() })
        assertEquals("absent-by-spec", FeatureCoverage.entry("live-13")?.detector)
        assertEquals("absent-by-spec", FeatureCoverage.entry("live-14")?.detector)
    }

    @Test fun featureIdDerivation() {
        assertEquals("full-player", ErrorReporter.featureIdFor("player", "playback-error"))
        assertEquals("import-link", ErrorReporter.featureIdFor("x", ErrorReporter.TYPE_IMPORT_ERROR))
    }
}
