package com.aurumtv.app.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStabilityProbeTest {
    @Test
    fun `all 218 techniques classified exactly once`() {
        val all = LiveStabilityProbe.PRESENT + LiveStabilityProbe.PARTIAL +
            LiveStabilityProbe.MISSING +
            LiveStabilityProbe.NOT_APPLICABLE_OR_CONFLICT
        assertEquals(218, all.size)
        assertEquals((1..218).toSet(), all)
        assertTrue(17 in LiveStabilityProbe.NOT_APPLICABLE_OR_CONFLICT)
        assertTrue(111 in LiveStabilityProbe.PRESENT)
        assertTrue(139 in LiveStabilityProbe.PRESENT)
    }
}
