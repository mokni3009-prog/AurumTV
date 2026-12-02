package com.aurumtv.app.selftest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfTestPartialTest {

    @Test
    fun `timeout preserves completed checks instead of total one`() {
        val completed = listOf(
            SelfTest.Check("eng-exo", "engines", SelfTest.Status.PASS, "ok"),
            SelfTest.Check("eng-vlc", "engines", SelfTest.Status.PASS, "ok"),
            SelfTest.Check("network", "network", SelfTest.Status.SKIP, "offline"),
        )
        val result = SelfTest.partialResult(completed, "TimeoutCancellationException", 10_453L)
        assertEquals(4, result.checks.size)
        assertEquals(2, result.passed)
        assertEquals(1, result.failed)
        assertEquals(listOf("self-test-error"), result.failedIds)
        assertEquals(10_453L, result.durationMs)
    }

    @Test
    fun `blocking http checks fit inside per-check budget`() {
        // connectTimeout + readTimeout apply separately and a blocking
        // socket call cannot be cancelled by withTimeoutOrNull.
        assertTrue(2L * SelfTest.HTTP_CHECK_TIMEOUT_MS <= SelfTest.PER_CHECK_TIMEOUT_MS)
    }
}
