package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityDecisionRegistryTest {
    @Test
    fun `all 43 decisions represented exactly once by technique`() {
        assertEquals(43, StabilityDecisionRegistry.ENTRIES.size)
        assertEquals(
            (1..43).toSet(),
            StabilityDecisionRegistry.ENTRIES.map { it.decision }.toSet(),
        )
        assertEquals(
            43,
            StabilityDecisionRegistry.ENTRIES.map { it.technique }.toSet().size,
        )
    }

    @Test
    fun `duplicates share one implementation key`() {
        val byKey = StabilityDecisionRegistry.ENTRIES.groupBy { it.implementationKey }
        assertEquals(2, byKey.getValue("ll-hls-blocking-reload").size)
        assertEquals(2, byKey.getValue("ll-hls-delta-updates").size)
        assertEquals(2, byKey.getValue("ll-hls-partial-segments").size)
        assertEquals(3, byKey.getValue("scripted-stream-alerts").size)
        assertTrue(
            StabilityDecisionRegistry.implementationKeys().size <
                StabilityDecisionRegistry.ALL_ENTRIES.size,
        )
    }

    @Test
    fun `rejected and server techniques are never app present`() {
        val rejected = StabilityDecisionRegistry.techniques(
            StabilityDecisionRegistry.Mode.REJECTED,
        )
        assertEquals(setOf(8, 17, 19, 25, 29, 78, 99, 140, 212), rejected)
        assertTrue(rejected.intersect(LiveStabilityProbe.PRESENT).isEmpty())
        val server = StabilityDecisionRegistry.techniques(
            StabilityDecisionRegistry.Mode.SERVER_CONTRACT,
        )
        assertTrue(server.intersect(LiveStabilityProbe.PRESENT).isEmpty())
        assertTrue(server.all { it in LiveStabilityProbe.PARTIAL })
    }

    @Test
    fun `final owner rulings resolve conflicts honestly`() {
        // DoH only: QUIC stays partial, no system-DNS exception.
        for (technique in listOf(202, 203)) {
            val entry = StabilityDecisionRegistry.entry(technique)!!
            assertEquals(StabilityDecisionRegistry.Mode.APP_PARTIAL, entry.mode)
            assertEquals("quic-doh-only-partial", entry.implementationKey)
        }
        // Tunnelling: conditional TV-only partial, not conflicting.
        val tunnelling = StabilityDecisionRegistry.entry(123)!!
        assertEquals(StabilityDecisionRegistry.Mode.APP_PARTIAL, tunnelling.mode)
        assertEquals("video-tunnelling-tv-conditional", tunnelling.implementationKey)
        assertTrue(
            StabilityDecisionRegistry.techniques(
                StabilityDecisionRegistry.Mode.CONFLICTING,
            ).isEmpty(),
        )
    }

    @Test
    fun `all 31 missing decisions represented, duplicates once`() {
        assertEquals(31, StabilityDecisionRegistry.MISSING_ENTRIES.size)
        assertEquals(
            (1..31).toSet(),
            StabilityDecisionRegistry.MISSING_ENTRIES.map { it.decision }.toSet(),
        )
        assertEquals(
            31,
            StabilityDecisionRegistry.MISSING_ENTRIES.map { it.technique }.toSet().size,
        )
        val cdn = StabilityDecisionRegistry.MISSING_ENTRIES
            .filter { it.implementationKey == "cdn-probe-no-cache" }
        assertEquals(setOf(64, 66, 77, 89), cdn.map { it.technique }.toSet())
        assertTrue(StabilityDecisionRegistry.isOwnerRejected(25))
        assertTrue(14 in StabilityDecisionRegistry.forcedOnTechniques())
        // No feature cancelled by the IP/MAC rule: optional-leak
        // techniques are partial pending intermediary choice.
        for (n in listOf(14, 15, 33, 64, 66, 77, 89, 90, 141, 147, 195, 214)) {
            assertEquals(
                n.toString(),
                StabilityDecisionRegistry.Mode.APP_PARTIAL,
                StabilityDecisionRegistry.entry(n)!!.mode,
            )
        }
        assertTrue(25 !in StabilityDecisionRegistry.forcedOnTechniques())
    }
}
