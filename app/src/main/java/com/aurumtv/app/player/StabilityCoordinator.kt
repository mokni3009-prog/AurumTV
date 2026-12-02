package com.aurumtv.app.player

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlin.math.min

/**
 * The engine ladder and recovery machine (three-layer-recovery +
 * multi-engine-coordination). One owner: every retry, every engine switch,
 * and every failure verdict passes through here. Engines never switch
 * themselves; the watchdog never acts alone — it reports, this class
 * decides.
 *
 * Rules enforced (do not weaken without a coach decision):
 * - Chain (Auto): ExoPlayer → VLC, one attempt per engine per item —
 *   except RTSP/MMS/RTMP/SRT/WebRTC/MoQ/HESP sources, which start
 *   on VLC first with ExoPlayer as the fallback.
 *   A tried engine is never tried again for the same item in the same
 *   session (session blacklist, per item key).
 * - Pinned mode (EXO / VLC): ONLY that engine. Failure shows
 *   «Lecture impossible» with NO switching. Same-engine L1 retries are
 *   still allowed (they are invisible and stay inside the chosen engine);
 *   the ladder never runs.
 * - Budgets: L1 ≤ 2 same-engine re-prepares (ExoPlayer's own 3-attempt
 *   policy lives inside its LoadErrorHandlingPolicy; VLC gets its
 *   L1 here because libvlc has no equivalent policy hook).
 *   L2 ≤ 1 switch per item. L3: when the ladder is exhausted and the
 *   item carries an alternateUrl that has not been used yet, one
 *   failover to that alternate source ([LadderDecision.TryAlternate]);
 *   884/permanent refusals never fail over.
 *   Whole recovery for one item is capped at ~30 s wall time.
 * - HTTP 884: zero retries at every layer, AND it counts as a source
 *   failure for the circuit breaker (coach decision 2026-12-01).
 * - Per-source circuit breaker (persisted when [prefs] is supplied):
 *   after N consecutive failures the source is skipped for a cooldown
 *   (5 min, doubling to 1 h max); one half-open probe after the cooldown
 *   decides whether it closes. Sources are keyed by a SHA-256 hash of the
 *   URL — the URL itself is never stored or logged.
 * - Retry-ratio guard: if recovery actions exceed the budget inside a
 *   10 s window, recovery pauses globally for 60 s (thundering-herd
 *   protection). The user still gets a message, never a silent stall.
 * - The machine only moves DOWN the layers (L1 → L2 → FAILED). It never
 *   goes back up by itself, and it never retries the same layer twice
 *   without a state change in between.
 */
class StabilityCoordinator(
    prefs: SharedPreferences? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val prefs: SharedPreferences? = prefs

    /** Per-item session state. Cleared when a new item starts. */
    private data class ItemSession(
        val triedEngines: MutableSet<EngineId> = mutableSetOf(),
        var sameEngineRetries: Int = 0,
        var startedAtMs: Long = 0L,
        var alternateUsed: Boolean = false,
    )

    private var sessionKey: String? = null
    private var session: ItemSession = ItemSession()

    /** Recovery action timestamps (10 s window) for the retry-ratio guard. */
    private val recentRecoveries = ArrayDeque<Long>()
    private var guardUntilMs: Long = 0L

    // ---- chain ----

    fun chainFor(mode: EngineMode): List<EngineId> = when (mode) {
        EngineMode.AUTO -> listOf(EngineId.EXO, EngineId.VLC)
        EngineMode.EXO -> listOf(EngineId.EXO)
        EngineMode.VLC -> listOf(EngineId.VLC)
    }

    /**
     * Item-aware chain. In AUTO, non-HTTP contribution/interactive
     * protocols route to VLC first, with ExoPlayer as fallback;
     * everything else keeps
     * ExoPlayer → VLC. Pinned modes are never rerouted. The URL scheme is
     * inspected only — the URL itself is never stored or logged.
     */
    fun chainFor(item: PlaybackItem, mode: EngineMode): List<EngineId> =
        if (mode == EngineMode.AUTO && isVlcFirstScheme(item.url)) {
            listOf(EngineId.VLC, EngineId.EXO)
        } else {
            chainFor(mode)
        }

    /** First engine to try for [item] in [mode] (AUTO routing applied). */
    fun firstEngineFor(item: PlaybackItem, mode: EngineMode): EngineId =
        chainFor(item, mode).first()

    private fun isVlcFirstScheme(url: String): Boolean =
        StabilityDecisionPolicy.isVlcFirst(url)

    /**
     * First engine to try for [item] in [mode], or null when the circuit
     * breaker for this source is open (caller shows [breakerMessage]).
     */
    fun beginPlayback(item: PlaybackItem, mode: EngineMode): EngineId? {
        val key = sourceKey(item.url)
        if (isBreakerOpen(key)) return null
        if (guardUntilMs > clockMs()) return null
        sessionKey = key
        session = ItemSession(startedAtMs = clockMs())
        return firstEngineFor(item, mode)
    }

    fun breakerMessage(item: PlaybackItem): String {
        val remainingMin = breakerRemainingMs(sourceKey(item.url)) / 60_000
        return if (remainingMin > 0) {
            "Source indisponible — réessayez dans $remainingMin min"
        } else {
            "Source indisponible"
        }
    }

    // ---- verdicts ----

    sealed interface LadderDecision {
        /** Same engine again after [delayMs] (layer 1, invisible). */
        data class RetrySameEngine(val delayMs: Long) : LadderDecision
        /** Clean handover to [engine] (layer 2). */
        data class TryEngine(val engine: EngineId) : LadderDecision
        /** Ladder exhausted: fail over once to the item's alternateUrl (layer 3). */
        data object TryAlternate : LadderDecision
        /** Recovery exhausted: show [message], no further automatic action. */
        data class Fail(val message: String) : LadderDecision
    }

    /**
     * The single decision point after an engine reports [error] for [item].
     * [mode] is the user's engine mode; [currentEngine] is the engine that
     * just failed.
     */
    fun reportError(
        item: PlaybackItem,
        mode: EngineMode,
        currentEngine: EngineId,
        error: PlaybackError,
    ): LadderDecision {
        val key = sourceKey(item.url)
        ensureSession(key)
        session.triedEngines += currentEngine

        // 884 / permanent refusals: zero retries, everywhere — and the
        // breaker records it as a source failure.
        if (error is PlaybackError.ProviderRefusal884) {
            recordSourceFailure(key)
            return LadderDecision.Fail(USER_MESSAGE_884)
        }
        if (error is PlaybackError.Drm) {
            recordSourceFailure(key)
            return LadderDecision.Fail(userMessageFor(error))
        }
        if (error is PlaybackError.Permanent4xx) {
            recordSourceFailure(key)
            // No retry of the refused source, ever. A different
            // source for the same channel (another enabled profile)
            // is L3 failover, not a retry; 884 above never does this.
            return failOrAlternate(item, error, userMessageFor(error))
        }
        if (error is PlaybackError.SourceDead) {
            recordSourceFailure(key)
            // L2 before L3: an untried engine in AUTO gets its
            // attempt first (VLC-first schemes must still fall back
            // to EXO). Only when the ladder is exhausted/pinned does
            // L3 fail over to the same channel from another enabled
            // profile (owner decision 2026-12-02).
            if (mode == EngineMode.AUTO) {
                val next = chainFor(item, mode)
                    .firstOrNull { it !in session.triedEngines }
                if (next != null) {
                    noteRecovery()
                    return LadderDecision.TryEngine(next)
                }
            }
            return failOrAlternate(item, error, USER_MESSAGE_SOURCE_DEAD)
        }

        // Wall-time cap: ~30 s of recovery for one item, then FAILED
        // (or one L3 failover to the alternate source, if present).
        if (clockMs() - session.startedAtMs > RECOVERY_WALL_CAP_MS) {
            return failOrAlternate(item, error, userMessageFor(error))
        }
        // Retry-ratio guard.
        if (isGuardTripped()) {
            return LadderDecision.Fail(userMessageFor(error))
        }

        // Fallback order follows the routed first engine (VLC → EXO for
        // non-HTTP protocols in AUTO, EXO → VLC otherwise).
        val chain = chainFor(item, mode)
        val pinned = mode != EngineMode.AUTO

        // Layer 1 — same-engine retry, transient network only, budget 2.
        if (error is PlaybackError.TransientNetwork ||
            error is PlaybackError.RateLimit429
        ) {
            if (session.sameEngineRetries < MAX_SAME_ENGINE_RETRIES) {
                session.sameEngineRetries++
                noteRecovery()
                val delay = if (error is PlaybackError.RateLimit429) {
                    RATE_LIMIT_DELAY_MS
                } else {
                    fullJitterBackoff(session.sameEngineRetries)
                }
                return LadderDecision.RetrySameEngine(delay)
            }
        }

        // Layer 2 — engine switch. Never in pinned mode, never to an
        // engine already tried for this item, never more than 2 switches.
        if (!pinned && error.warrantsEngineSwitch) {
            val next = chain.firstOrNull { it !in session.triedEngines }
            if (next != null) {
                noteRecovery()
                return LadderDecision.TryEngine(next)
            }
        }

        // Decoder errors in pinned mode, or ladder exhausted.
        if (error is PlaybackError.Decoder) {
            return failOrAlternate(item, error, USER_MESSAGE_UNSUPPORTED_FORMAT)
        }
        return failOrAlternate(item, error, userMessageFor(error))
    }

    /**
     * Layer 3 verdict: [LadderDecision.TryAlternate] once, when the
     * ladder is exhausted, the item carries a usable alternateUrl, and
     * the error is not a permanent refusal (884/permanent never fail
     * over). Otherwise plain [LadderDecision.Fail] with [message].
     */
    private fun failOrAlternate(
        item: PlaybackItem,
        error: PlaybackError,
        message: String,
    ): LadderDecision {
        val alternate = item.alternateUrl
        if (error !is PlaybackError.ProviderRefusal884 &&
            error !is PlaybackError.Drm &&
            !alternate.isNullOrBlank() &&
            alternate != item.url &&
            !session.alternateUsed
        ) {
            session.alternateUsed = true
            noteRecovery()
            return LadderDecision.TryAlternate
        }
        return LadderDecision.Fail(message)
    }

    /** A freeze (watchdog W1/W3) is an engine crash: switch, after release. */
    fun reportFreeze(
        item: PlaybackItem,
        mode: EngineMode,
        currentEngine: EngineId,
    ): LadderDecision =
        reportError(item, mode, currentEngine, PlaybackError.EngineCrash("watchdog-freeze"))

    /**
     * Sustained healthy playback: reset all budgets for this item and
     * close the breaker for the source. Call after ~30 s of advancing
     * position (three-layer-recovery §1: budgets reset on success).
     */
    fun reportPlaying(item: PlaybackItem, engine: EngineId) {
        val key = sourceKey(item.url)
        ensureSession(key)
        session.sameEngineRetries = 0
        session.triedEngines.clear()
        session.alternateUsed = false
        session.startedAtMs = clockMs()
        clearSourceFailure(key)
    }

    // ---- circuit breaker ----

    private fun isBreakerOpen(key: String): Boolean {
        val openUntil = breakerOpenUntil(key)
        if (openUntil == 0L) return false
        if (clockMs() >= openUntil) {
            // Half-open: one probe attempt is allowed; the outcome decides.
            return false
        }
        return true
    }

    private fun breakerRemainingMs(key: String): Long {
        val openUntil = breakerOpenUntil(key)
        if (openUntil == 0L) return 0L
        return maxOf(0L, openUntil - clockMs())
    }

    private fun recordSourceFailure(key: String) {
        val failures = breakerFailures(key) + 1
        // Breaker opens only after N consecutive failures (skill §5);
        // a single 884/permanent refusal counts, but must not block
        // manual retry for 5 minutes on its own.
        if (failures < BREAKER_FAILURE_THRESHOLD) {
            prefs?.edit()?.putInt(breakerKey(key, "failures"), failures)?.apply()
            if (prefs == null) memoryBreaker[key] = BreakerState(failures, 0L)
            return
        }
        val backoff = min(
            BREAKER_BASE_COOLDOWN_MS * (1L shl min(failures - 1, 4)),
            BREAKER_MAX_COOLDOWN_MS,
        )
        prefs?.edit()
            ?.putInt(breakerKey(key, "failures"), failures)
            ?.putLong(breakerKey(key, "openUntil"), clockMs() + backoff)
            ?.apply()
        // In-memory fallback when no prefs were supplied.
        if (prefs == null) {
            memoryBreaker[key] = BreakerState(failures, clockMs() + backoff)
        }
    }

    private fun clearSourceFailure(key: String) {
        prefs?.edit()
            ?.remove(breakerKey(key, "failures"))
            ?.remove(breakerKey(key, "openUntil"))
            ?.apply()
        memoryBreaker.remove(key)
    }

    private fun breakerFailures(key: String): Int =
        prefs?.getInt(breakerKey(key, "failures"), 0) ?: memoryBreaker[key]?.failures ?: 0

    private fun breakerOpenUntil(key: String): Long =
        prefs?.getLong(breakerKey(key, "openUntil"), 0L) ?: memoryBreaker[key]?.openUntil ?: 0L

    private data class BreakerState(val failures: Int, val openUntil: Long)
    private val memoryBreaker = mutableMapOf<String, BreakerState>()

    private fun breakerKey(sourceKey: String, field: String) = "breaker_${sourceKey}_$field"

    // ---- helpers ----

    private fun ensureSession(key: String) {
        if (sessionKey != key) {
            sessionKey = key
            session = ItemSession(startedAtMs = clockMs())
        }
    }

    private fun noteRecovery() {
        val now = clockMs()
        recentRecoveries.addLast(now)
        while (recentRecoveries.isNotEmpty() && now - recentRecoveries.first() > 10_000) {
            recentRecoveries.removeFirst()
        }
    }

    private fun isGuardTripped(): Boolean {
        val now = clockMs()
        if (now < guardUntilMs) return true
        if (recentRecoveries.size >= MAX_RECOVERIES_PER_10S) {
            guardUntilMs = now + GUARD_COOLDOWN_MS
            recentRecoveries.clear()
            return true
        }
        return false
    }

    /** Full-jitter backoff: random in [0, delay], 1s → 2s, cap 8s. */
    private fun fullJitterBackoff(attempt: Int): Long {
        val base = min(1000L shl (attempt - 1), 8000L)
        return kotlin.random.Random.nextLong(0, base + 1)
    }

    companion object {
        const val MAX_SAME_ENGINE_RETRIES: Int = 2
        const val RECOVERY_WALL_CAP_MS: Long = 30_000L
        const val RATE_LIMIT_DELAY_MS: Long = 10_000L
        const val MAX_RECOVERIES_PER_10S: Int = 8
        const val GUARD_COOLDOWN_MS: Long = 60_000L
        const val BREAKER_FAILURE_THRESHOLD: Int = 3
        const val BREAKER_BASE_COOLDOWN_MS: Long = 5 * 60_000L
        const val BREAKER_MAX_COOLDOWN_MS: Long = 60 * 60_000L

        const val USER_MESSAGE_884: String = "Refus du fournisseur (884) — réessayez plus tard"
        const val USER_MESSAGE_SOURCE_DEAD: String = "Source indisponible"
        const val USER_MESSAGE_UNSUPPORTED_FORMAT: String = "Format non pris en charge"
        const val USER_MESSAGE_NETWORK: String = "Vérifiez votre connexion"
        const val USER_MESSAGE_DRM: String = "Contenu protégé — lecture impossible"
        const val USER_MESSAGE_GENERIC: String = "Lecture impossible"

        fun userMessageFor(error: PlaybackError): String = when (error) {
            is PlaybackError.ProviderRefusal884 -> USER_MESSAGE_884
            is PlaybackError.SourceDead -> USER_MESSAGE_SOURCE_DEAD
            is PlaybackError.Decoder -> USER_MESSAGE_UNSUPPORTED_FORMAT
            is PlaybackError.TransientNetwork,
            is PlaybackError.RateLimit429 -> USER_MESSAGE_NETWORK
            is PlaybackError.Drm -> USER_MESSAGE_DRM
            else -> USER_MESSAGE_GENERIC
        }

        /**
         * Source identity for the session blacklist and the breaker.
         * A SHA-256 hash, truncated: the URL itself is never stored,
         * never logged, never put in a report (privacy rule).
         */
        fun sourceKey(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(url.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Convenience for the host: the shared-preferences file for recovery state. */
fun Context.recoveryPrefs(): SharedPreferences =
    getSharedPreferences("aurum_player_recovery", Context.MODE_PRIVATE)
