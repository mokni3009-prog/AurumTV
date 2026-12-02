package com.aurumtv.app.player

/**
 * Pure policy for owner stability decisions. No URL is stored or logged.
 */
internal object StabilityDecisionPolicy {

    /** First-frame deadline: live 10 s, VOD 15 s, extended while progress is seen. */
    fun firstFrameDeadlineMs(
        isLive: Boolean,
        elapsedMs: Long,
        lastProgressElapsedMs: Long,
    ): Long {
        val base = if (isLive) 10_000L else 15_000L
        if (lastProgressElapsedMs < 0L || elapsedMs < base) return base
        // Recent progress extends the deadline in bounded 5 s steps.
        if (elapsedMs - lastProgressElapsedMs > 1_000L) return base
        val steps = maxOf(1L, (elapsedMs - base + 4_999L) / 5_000L)
        return base + steps * 5_000L
    }


    /** Full attempt chain for giveup reporting: "EXO:Decoder>VLC:SourceDead". */
    fun formatGiveUpChain(attempts: List<Pair<String, String>>): String =
        attempts.joinToString(">") { (engine, error) -> "$engine:$error" }
            .ifEmpty { "none" }


    /**
     * Bounded wait for a recreated video surface before a recovery
     * prepare: same base budget as the first-frame deadline, never
     * indefinite (a permanently gone surface still fails honestly).
     */
    fun surfaceWaitDeadlineMs(isLive: Boolean): Long =
        firstFrameDeadlineMs(isLive, elapsedMs = 0L, lastProgressElapsedMs = -1L)

    /**
     * No-rendered-frame reporting guard (2026-12-02 VLC batch): a
     * genuine no-frame with a valid attached surface on the still-
     * active attempt reports. A detached surface already produced
     * its own surface-missing/destroyed report, and a superseded or
     * released attempt (post-giveup) must not report stale state
     * (field: Paused/detached 19 s after giveup).
     */
    fun shouldReportNoRenderedFrame(
        attemptStillActive: Boolean,
        surfaceAttached: Boolean,
    ): Boolean = attemptStillActive && surfaceAttached

    /**
     * VLC vout re-attach recovery: Playing signalled (stream opened,
     * buffering complete) but no vout/layout yet means the surface
     * attach was lost (old-player teardown race / surface recreation
     * mid-prepare), not that the source is dead. One bounded
     * re-attach per attempt; genuine no-frame still reaches the
     * first-frame deadline and reports.
     */
    fun shouldReattachVlcVout(
        playingSignalled: Boolean,
        voutCount: Int,
        videoLayoutReady: Boolean,
        surfaceValid: Boolean,
        alreadyReattached: Boolean,
        released: Boolean,
    ): Boolean = playingSignalled && surfaceValid && !alreadyReattached &&
        !released && (voutCount <= 0 || !videoLayoutReady)

    /** VVC/H.266 is never filtered out (decision 26). */
    fun isVvcMime(mimeType: String?): Boolean {
        val mime = mimeType?.lowercase().orEmpty()
        return mime == "video/vvc" || mime == "video/h266" ||
            mime.contains("vvc1") || mime.contains("h266")
    }
}
