package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStabilityProbeTest {
    @Test
    fun `all 218 techniques classified exactly once`() {
        val all = LiveStabilityProbe.PRESENT + LiveStabilityProbe.PARTIAL +
            LiveStabilityProbe.MISSING +
            LiveStabilityProbe.OWNER_REJECTED
        assertEquals(218, all.size)
        assertEquals((1..218).toSet(), all)
        assertEquals(93, LiveStabilityProbe.PRESENT.size)
        assertEquals(116, LiveStabilityProbe.PARTIAL.size)
        assertEquals(0, LiveStabilityProbe.MISSING.size)
        assertEquals(9, LiveStabilityProbe.OWNER_REJECTED.size)
        assertTrue(17 in LiveStabilityProbe.OWNER_REJECTED)
        assertTrue(111 in LiveStabilityProbe.PRESENT)
        assertTrue(139 in LiveStabilityProbe.PRESENT)
        assertTrue(20 in LiveStabilityProbe.PRESENT)
        assertTrue(21 in LiveStabilityProbe.PRESENT)
        assertTrue(19 in LiveStabilityProbe.OWNER_REJECTED)
        assertTrue(25 in LiveStabilityProbe.OWNER_REJECTED)
        assertTrue(63 in LiveStabilityProbe.PRESENT)
        assertTrue(194 in LiveStabilityProbe.PRESENT)
        assertTrue(14 in LiveStabilityProbe.PARTIAL)
        // Privacy suspension is partial, never cancelled/rejected:
        // CMCD (141), WebRTC (33), probes/prefetch/key checks stay.
        for (n in listOf(14, 15, 33, 64, 66, 77, 89, 90, 141, 147, 195, 214)) {
            assertTrue(n.toString(), n in LiveStabilityProbe.PARTIAL)
            assertTrue(n.toString(), n !in LiveStabilityProbe.OWNER_REJECTED)
        }
    }

    @Test
    fun `monitor timestamps dedup distinct failures and rejected`() {
        val core = LiveStabilityProbe.MonitorCore(setOf(25))
        assertTrue(core.record(14, LiveStabilityProbe.Status.FAILED, "EXO", "a", 1000))
        // Same distinct failure inside process: deduplicated.
        assertTrue(!core.record(14, LiveStabilityProbe.Status.FAILED, "EXO", "a", 2000))
        // Different detail/engine: distinct, never hidden.
        assertTrue(core.record(14, LiveStabilityProbe.Status.FAILED, "EXO", "b", 3000))
        assertTrue(core.record(14, LiveStabilityProbe.Status.FAILED, "VLC", "a", 4000))
        // Owner-rejected never reported as broken approved feature.
        assertTrue(!core.record(25, LiveStabilityProbe.Status.FAILED, "EXO", "a", 5000))
        val state = core.state(14)!!
        assertEquals(4000L, state.failedAtMs)
        assertEquals(4000L, state.lastEventAtMs)
        assertEquals(
            LiveStabilityProbe.Status.NOT_APPLICABLE, core.state(25)!!.status,
        )
    }
}
