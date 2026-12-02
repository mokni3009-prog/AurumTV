package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner 2026-12-02: no automatic retry in the selected engine and
 * no second source for the same channel — every error ends in Fail.
 */
class StabilityCoordinatorFailTest {

    private fun item() = PlaybackItem(
        url = "https://example.invalid/a", title = "t", isLive = true,
    )

    @Test
    fun `source dead fails in every mode`() {
        for (mode in EngineMode.entries) {
            val coordinator = StabilityCoordinator()
            assertEquals(mode.name, coordinator.beginPlayback(item(), mode)?.name)
            val decision = coordinator.reportError(
                item(), mode, EngineId.valueOf(mode.name), PlaybackError.SourceDead(),
            )
            assertTrue(decision is StabilityCoordinator.RecoveryDecision.Fail)
            assertEquals(
                StabilityCoordinator.USER_MESSAGE_SOURCE_DEAD,
                (decision as StabilityCoordinator.RecoveryDecision.Fail).message,
            )
        }
    }

    @Test
    fun `transient network 429 and behind live window fail without retry`() {
        for (error in listOf(
            PlaybackError.TransientNetwork(),
            PlaybackError.RateLimit429(),
            PlaybackError.BehindLiveWindow(),
        )) {
            val coordinator = StabilityCoordinator()
            coordinator.beginPlayback(item(), EngineMode.EXO)
            val decision = coordinator.reportError(
                item(), EngineMode.EXO, EngineId.EXO, error,
            )
            assertTrue(
                error.javaClass.simpleName,
                decision is StabilityCoordinator.RecoveryDecision.Fail,
            )
        }
    }

    @Test
    fun `decoder never switches engine`() {
        for (mode in EngineMode.entries) {
            val coordinator = StabilityCoordinator()
            coordinator.beginPlayback(item(), mode)
            val decision = coordinator.reportError(
                item(), mode, EngineId.valueOf(mode.name), PlaybackError.Decoder(),
            )
            assertTrue(decision is StabilityCoordinator.RecoveryDecision.Fail)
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
    fun `404 fails clearly without retry`() {
        val coordinator = StabilityCoordinator()
        coordinator.beginPlayback(item(), EngineMode.EXO)
        val decision = coordinator.reportError(
            item(), EngineMode.EXO, EngineId.EXO, PlaybackError.Permanent4xx(404),
        )
        assertTrue(decision is StabilityCoordinator.RecoveryDecision.Fail)
    }

    @Test
    fun `884 fails with zero retries`() {
        val coordinator = StabilityCoordinator()
        coordinator.beginPlayback(item(), EngineMode.EXO)
        val decision = coordinator.reportError(
            item(), EngineMode.EXO, EngineId.EXO, PlaybackError.ProviderRefusal884(),
        )
        assertTrue(decision is StabilityCoordinator.RecoveryDecision.Fail)
        assertEquals(
            StabilityCoordinator.USER_MESSAGE_884,
            (decision as StabilityCoordinator.RecoveryDecision.Fail).message,
        )
    }

}
