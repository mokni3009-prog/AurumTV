package com.aurumtv.app.player

/**
 * Pure freeze detector (runtime-watchdogs §3) — no Android, no player, no
 * clock. The [PlayerController] samples it on its own 2 s coroutine loop,
 * never on player events (a frozen player emits no events — a detector
 * built on them is starved exactly when it is needed).
 *
 * - W1 progress/freeze: 5 consecutive zero-movement samples while PLAYING
 *   (≈10 s) → [Verdict.FROZEN].
 * - W3 wedged buffering: 15 consecutive samples in BUFFERING (≈30 s,
 *   deliberately past the deepest reconnect backoff) → [Verdict.BUFFERING_WEDGED].
 * - A pause is never a stall: every sample is gated on `playWhenReady`,
 *   and PAUSED/IDLE resets the counters.
 *
 * Deliberately NOT implemented: the black-frame watchdog (P-042 — judged
 * not applicable in three-layer-recovery §7 and libmpv-android §10: no
 * pixel access on the mpv path, so a pixel watchdog cannot be built there).
 * Freeze is detected by position + state, never by pixels.
 *
 * Unit-testable with a scripted position source and a fake cadence; a mock
 * that emits position events on schedule cannot reproduce a freeze.
 */
class StallDetector {

    enum class SampleState { PLAYING, BUFFERING, PAUSED, IDLE }

    enum class Verdict { HEALTHY, FROZEN, BUFFERING_WEDGED }

    private var lastPositionMs: Long = -1L
    private var frozenSamples: Int = 0
    private var bufferingSamples: Int = 0

    fun sample(positionMs: Long, state: SampleState, playWhenReady: Boolean): Verdict {
        if (!playWhenReady || state == SampleState.PAUSED || state == SampleState.IDLE) {
            reset()
            return Verdict.HEALTHY
        }
        return when (state) {
            SampleState.PLAYING -> {
                if (lastPositionMs >= 0 && positionMs == lastPositionMs) {
                    frozenSamples++
                } else {
                    frozenSamples = 0
                }
                lastPositionMs = positionMs
                bufferingSamples = 0
                if (frozenSamples >= FROZEN_SAMPLES) Verdict.FROZEN else Verdict.HEALTHY
            }
            SampleState.BUFFERING -> {
                bufferingSamples++
                if (bufferingSamples >= BUFFERING_WEDGED_SAMPLES) {
                    Verdict.BUFFERING_WEDGED
                } else {
                    Verdict.HEALTHY
                }
            }
            else -> Verdict.HEALTHY
        }
    }

    /** Call on sustained healthy playback: reaching READY resets the budget. */
    fun reset() {
        lastPositionMs = -1L
        frozenSamples = 0
        bufferingSamples = 0
    }

    companion object {
        const val FROZEN_SAMPLES: Int = 5
        const val BUFFERING_WEDGED_SAMPLES: Int = 15
    }
}
