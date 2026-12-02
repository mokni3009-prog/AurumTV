package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityCoordinatorAlternateTest {

    @Test
    fun `source dead fails over once to alternate`() {
        val coordinator = StabilityCoordinator()
        val item = PlaybackItem(
            url = "https://example.invalid/a",
            title = "t",
            isLive = true,
            alternateUrl = "https://example.invalid/b",
        )
        coordinator.beginPlayback(item, EngineMode.AUTO)
        val decision = coordinator.reportError(
            item, EngineMode.AUTO, EngineId.EXO, PlaybackError.SourceDead(),
        )
        assertTrue(decision is StabilityCoordinator.LadderDecision.TryAlternate)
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
