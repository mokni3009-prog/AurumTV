package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityDecisionRegistryTest {
    @Test
    fun `remaining decisions represented exactly once by technique`() {
        assertEquals(38, StabilityDecisionRegistry.ENTRIES.size)
        assertEquals(
            ((1..43).toSet() - setOf(27, 33, 34, 35, 36)),
            StabilityDecisionRegistry.ENTRIES.map { it.decision }.toSet(),
        )
        assertEquals(
            38,
            StabilityDecisionRegistry.ENTRIES.map { it.technique }.toSet().size,
        )
    }

    @Test
    fun `duplicates share one implementation key`() {
        val byKey = StabilityDecisionRegistry.ENTRIES.groupBy { it.implementationKey }
        assertEquals(4, byKey.getValue("owner-deleted-ll-hls").size)
        assertEquals(2, byKey.getValue("ll-hls-partial-segments").size)
        assertEquals(3, byKey.getValue("owner-deleted-interstitials-alerts").size)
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
        assertTrue(20 in rejected && 94 in rejected && 181 in rejected)
        assertTrue(108 in rejected && 188 in rejected && 194 in rejected)
        assertTrue(rejected.intersect(LiveStabilityProbe.PRESENT).isEmpty())
        val server = StabilityDecisionRegistry.techniques(
            StabilityDecisionRegistry.Mode.SERVER_CONTRACT,
        )
        assertTrue(server.intersect(LiveStabilityProbe.PRESENT).isEmpty())
        assertTrue(server.all { it in LiveStabilityProbe.PARTIAL })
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
        // CDN probing + prefetch active: APP mode.
        for (n in listOf(14, 15, 64, 66, 77, 89, 90, 147)) {
            assertEquals(
                n.toString(),
                StabilityDecisionRegistry.Mode.APP,
                StabilityDecisionRegistry.entry(n)!!.mode,
            )
        }
        for (n in listOf(33, 141)) {
            assertEquals(
                n.toString(),
                StabilityDecisionRegistry.Mode.APP_PARTIAL,
                StabilityDecisionRegistry.entry(n)!!.mode,
            )
        }
        assertTrue(25 !in StabilityDecisionRegistry.forcedOnTechniques())
    }
}
