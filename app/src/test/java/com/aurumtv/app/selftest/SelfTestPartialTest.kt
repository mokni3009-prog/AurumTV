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

    @Test
    fun `cold launch timeout is fixed by lanes not by a bigger budget`() {
        // Field red 2026-12-03: 29 PASS then self-test-timeout at
        // 10,521 ms; the last 9 checks never ran. Budget and
        // catalogue stay exactly as specified.
        assertEquals(10_000L, SelfTest.TOTAL_BUDGET_MS)
        assertEquals(38, SelfTest.checkCount)
        assertEquals(38, SelfTest.checkIds.toSet().size)
    }

    @Test
    fun `native ui and stateful checks share one sequential lane`() {
        val serial = listOf(
            "eng-mpv", "eng-vlc", "eng-exo", "audio", "subs",
            "ui-layouts", "preview-169", "db", "search-fav-manage",
            "settings-parental",
        )
        assertEquals(setOf(0), serial.map { SelfTest.laneOf(it) }.toSet())
    }

    @Test
    fun `each blocking network check gets its own lane`() {
        val network = listOf("dns", "stream", "update", "reporter")
        val lanes = network.map { SelfTest.laneOf(it) }
        assertEquals(network.size, lanes.toSet().size)
        assertTrue(lanes.none { it == 0 || it == 1 })
        // The instant connectivity check stays with the pure lane.
        assertEquals(1, SelfTest.laneOf("network"))
    }

    @Test
    fun `every catalogue check is assigned to exactly one lane`() {
        val lanes = SelfTest.checkIds.groupBy { SelfTest.laneOf(it) }
        assertEquals(38, lanes.values.sumOf { it.size })
        assertEquals(SelfTest.checkIds.toSet(), lanes.values.flatten().toSet())
    }

    @Test
    fun `result order is catalogue order whatever lane finished first`() {
        val completed = listOf(
            SelfTest.Check("sleep-timer", "media", SelfTest.Status.PASS, "ok"),
            SelfTest.Check("self-test-timeout", "run", SelfTest.Status.FAIL, "budget spent"),
            SelfTest.Check("eng-mpv", "engines", SelfTest.Status.PASS, "ok"),
            SelfTest.Check("dns", "network", SelfTest.Status.PASS, "ok"),
        )
        assertEquals(
            listOf("eng-mpv", "dns", "sleep-timer", "self-test-timeout"),
            SelfTest.orderChecks(completed).map { it.id },
        )
    }
}
