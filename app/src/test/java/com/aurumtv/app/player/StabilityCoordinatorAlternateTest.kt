package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityCoordinatorAlternateTest {

    @Test
    fun `source dead tries untried engine before alternate`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a",
            title = "t",
            isLive = true,
            alternateUrl = "https://example.invalid/b",
        )
        coordinator.beginPlayback(item, EngineMode.AUTO)
        val first = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.SourceDead(),
        )
        assertTrue(first is StabilityCoordinator.LadderDecision.TryEngine)
        assertEquals(
            EngineId.VLC,
            (first as StabilityCoordinator.LadderDecision.TryEngine).engine,
        )
        val second = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.VLC, PlaybackError.SourceDead(),
        )
        assertTrue(second is StabilityCoordinator.LadderDecision.TryAlternate)
    }

    @Test
    fun `healthy playback resets ladder for mid-playback failure`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a", title = "t", isLive = true,
        )
        coordinator.beginPlayback(item, EngineMode.AUTO)
        coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.Decoder(),
        )
        coordinator.reportPlaying(item, EngineId.VLC)
        val decision = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.VLC, PlaybackError.Decoder(),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.TryEngine)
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
        coordinator.beginPlayback(item, EngineMode.AUTO)
        val decision = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.Permanent4xx(404),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.TryAlternate)
    }

    @Test
    fun `404 without alternate fails clearly`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a", title = "t", isLive = true,
        )
        coordinator.beginPlayback(item, EngineMode.AUTO)
        val decision = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.Permanent4xx(404),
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
        coordinator.beginPlayback(item, EngineMode.AUTO)
        val decision = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.ProviderRefusal884(),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.Fail)
        assertEquals(
            StabilityCoordinator.USER_MESSAGE_884,
            (decision as StabilityCoordinator.LadderDecision.Fail).message,
        )
    }
}
