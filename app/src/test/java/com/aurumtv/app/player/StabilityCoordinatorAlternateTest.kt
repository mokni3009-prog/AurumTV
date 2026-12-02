package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityCoordinatorAlternateTest {

    @Test
    fun `source dead uses same-engine alternate directly in both modes`() {
        for (mode in EngineMode.entries) {
            val coordinator = StabilityCoordinator()
            val item = PlaybackItem(
                url = "https://example.invalid/a",
                title = "t",
                isLive = true,
                alternateUrl = "https://example.invalid/b",
            )
            assertEquals(mode.name, coordinator.beginPlayback(item, mode)?.name)
            val decision = coordinator.reportError(
                item, mode, EngineId.valueOf(mode.name), PlaybackError.SourceDead(),
            )
            assertTrue(decision is StabilityCoordinator.LadderDecision.TryAlternate)
        }
    }

    @Test
    fun `decoder never switches engine`() {
        for (mode in EngineMode.entries) {
            val coordinator = StabilityCoordinator()
            val item = PlaybackItem(
                url = "https://example.invalid/a", title = "t", isLive = true,
            )
            coordinator.beginPlayback(item, mode)
            val decision = coordinator.reportError(
                item, mode, EngineId.valueOf(mode.name), PlaybackError.Decoder(),
            )
            assertTrue(decision is StabilityCoordinator.LadderDecision.Fail)
        }
    }

    @Test
    fun `selected engine is exact for every protocol`() {
        for (mode in EngineMode.entries) {
            for (url in listOf(
                "https://example.invalid/live.m3u8",
                "rtsp://example.invalid/stream",
                "rtmp://example.invalid/live",
                "srt://example.invalid:9000",
            )) {
                val coordinator = StabilityCoordinator()
                val item = PlaybackItem(url = url, title = "t", isLive = true)
                assertEquals(mode.name, coordinator.beginPlayback(item, mode)?.name)
            }
        }
    }

    @Test
    fun `404 fails over to alternate profile but never retries same source`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a",
            title = "t",
            isLive = true,
            alternateUrl = "https://example.invalid/b",
        )
        coordinator.beginPlayback(item, EngineMode.EXO)
        val decision = coordinator.reportError(
            item, EngineMode.EXO, EngineId.EXO, PlaybackError.Permanent4xx(404),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.TryAlternate)
    }

    @Test
    fun `404 without alternate fails clearly`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a", title = "t", isLive = true,
        )
        coordinator.beginPlayback(item, EngineMode.EXO)
        val decision = coordinator.reportError(
            item, EngineMode.EXO, EngineId.EXO, PlaybackError.Permanent4xx(404),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.Fail)
    }

    @Test
    fun `884 never fails over`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a",
            title = "t",
            isLive = true,
            alternateUrl = "https://example.invalid/b",
        )
        coordinator.beginPlayback(item, EngineMode.EXO)
        val decision = coordinator.reportError(
            item, EngineMode.EXO, EngineId.EXO, PlaybackError.ProviderRefusal884(),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.Fail)
        assertEquals(
            StabilityCoordinator.USER_MESSAGE_884,
            (decision as StabilityCoordinator.LadderDecision.Fail).message,
        )
    }
}
