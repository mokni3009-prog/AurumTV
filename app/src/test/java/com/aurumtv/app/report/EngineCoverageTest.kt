package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCoverageTest {
    @Test
    fun `both engines audited with honest partials`() {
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
        assertEquals(
            EngineCoverage.Coverage.PARTIAL,
            EngineCoverage.coverage(EngineCoverage.Engine.VLC, "quic-doh-only"),
        )
        assertEquals(
            EngineCoverage.Coverage.ENGINE,
            EngineCoverage.coverage(
                EngineCoverage.Engine.VLC,
                "stats-download-buffer-dropped-resolution",
            ),
        )
        // Traitement d'image removed by owner 2026-12-02: no rows.
        assertFalse(EngineCoverage.ROWS.any {
            it.key in setOf("image-deinterlace", "image-frame-rate-matching")
        })
        // Optional direct egress suspended pending proxy: partial in
        // both engines, retained — never rejected/cancelled.
        for (key in listOf(
            "adjacent-preload-fast-zap", "smart-prefetch-metered-gate",
            "cdn-probe-fastest-edge", "key-reachability-refetch",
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

    @Test
    fun `no auto row and maximum speed shared`() {
        assertFalse(EngineCoverage.ROWS.any {
            it.key.contains("auto-locked") || it.note.contains("AUTO locked")
        })
        for (engine in EngineCoverage.Engine.entries) {
            assertEquals(
                EngineCoverage.Coverage.SHARED,
                EngineCoverage.coverage(engine, "maximum-internet-speed"),
            )
        }
    }
}
