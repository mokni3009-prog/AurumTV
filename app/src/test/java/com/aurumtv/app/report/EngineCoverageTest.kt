package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCoverageTest {
    @Test
    fun `all three engines audited with honest partials`() {
        assertTrue(EngineCoverage.ROWS.isNotEmpty())
        assertEquals(
            EngineCoverage.ROWS.size,
            EngineCoverage.ROWS.map { it.key }.toSet().size,
        )
        for (engine in EngineCoverage.Engine.entries) {
            val counts = EngineCoverage.counts(engine)
            assertEquals(EngineCoverage.ROWS.size, counts.values.sum())
            assertTrue((counts[EngineCoverage.Coverage.PARTIAL] ?: 0) > 0)
            assertTrue((counts[EngineCoverage.Coverage.SHARED] ?: 0) > 0)
        }
        assertEquals(
            EngineCoverage.Coverage.REJECTED,
            EngineCoverage.coverage(
                EngineCoverage.Engine.EXO, "ll-hls-partial-rejected",
            ),
        )
        assertEquals(
            EngineCoverage.Coverage.REJECTED,
            EngineCoverage.coverage(
                EngineCoverage.Engine.VLC, "ll-hls-partial-rejected",
            ),
        )
        // CDN probing + prefetch active and shared across engines.
        for (key in listOf(
            "adjacent-preload-fast-zap", "smart-prefetch-metered-gate",
            "cdn-probe-fastest-edge",
        )) {
            for (engine in EngineCoverage.Engine.entries) {
                assertEquals(
                    key, EngineCoverage.Coverage.SHARED,
                    EngineCoverage.coverage(engine, key),
                )
            }
        }
        for (key in listOf(
            "cmcd-stream-server-only",
            "protocol-selected-engine-only",
        )) {
            for (engine in EngineCoverage.Engine.entries) {
                assertEquals(
                    key, EngineCoverage.Coverage.PARTIAL,
                    EngineCoverage.coverage(engine, key),
                )
            }
        }
    }

}
