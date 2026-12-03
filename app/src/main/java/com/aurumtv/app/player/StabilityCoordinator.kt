package com.aurumtv.app.player

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlin.math.min

/**
 * The selected-engine failure verdict. One owner: every failure
 * verdict passes through here. Engines never switch themselves.
 *
 * Rules enforced (do not weaken without a coach decision):
 * - No automatic engine switching (owner 2026-12-02): the switching
 *   executor code is deleted; user alone chooses mpv (default),
 *   VLC or ExoPlayer. ONLY that engine runs, for every protocol.
 * - Automatic retry returned (owner 2026-12-03) in the SAME selected
 *   engine only, controller-level via AutomaticRetryPolicy. No second
 *   source. This coordinator still gives the final Fail verdict after
 *   the retry budget or for a non-retryable error.
 * - HTTP 884: zero retries at every layer, AND it counts as a source
 *   failure for the circuit breaker (coach decision 2026-12-01).
 * - Per-source circuit breaker (persisted when [prefs] is supplied):
 *   after N consecutive failures the source is skipped for a cooldown
 *   (5 min, doubling to 1 h max); one half-open probe after the cooldown
 *   decides whether it closes. Sources are keyed by a SHA-256 hash of the
 *   URL — the URL itself is never stored or logged.
 */
class StabilityCoordinator(
    prefs: SharedPreferences? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val prefs: SharedPreferences? = prefs

    /**
     * First engine to try for [item] in [mode], or null when the circuit
     * breaker for this source is open (caller shows [breakerMessage]).
     */
    fun beginPlayback(item: PlaybackItem, mode: EngineMode): EngineId? {
        if (isBreakerOpen(sourceKey(item.url))) return null
        return when (mode) {
            EngineMode.MPV -> EngineId.MPV
            EngineMode.VLC -> EngineId.VLC
            EngineMode.EXO -> EngineId.EXO
        }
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

    sealed interface RecoveryDecision {
        /** Show [message]; no further automatic action. */
        data class Fail(val message: String) : RecoveryDecision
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
    ): RecoveryDecision {
        // Final verdict only (retry budget spent or non-retryable):
        // 884 / permanent refusals and dead sources count as source
        // failures for the circuit breaker. No second source/switching.
        if (error is PlaybackError.ProviderRefusal884 ||
            error is PlaybackError.Drm ||
            error is PlaybackError.Permanent4xx ||
            error is PlaybackError.SourceDead
        ) {
            recordSourceFailure(sourceKey(item.url))
        }
        return RecoveryDecision.Fail(userMessageFor(error))
    }

    /** Playback started: close the breaker for the source. */
    fun reportPlaying(item: PlaybackItem, engine: EngineId) {
        clearSourceFailure(sourceKey(item.url))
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

    companion object {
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
            is PlaybackError.RateLimit429,
            is PlaybackError.Server5xx -> USER_MESSAGE_NETWORK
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
