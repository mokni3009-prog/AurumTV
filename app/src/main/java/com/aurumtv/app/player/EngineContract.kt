package com.aurumtv.app.player

import android.view.Surface
import kotlinx.coroutines.flow.StateFlow

/**
 * Shared contract for the three playback engines (mpv / VLC / ExoPlayer).
 *
 * Skills applied:
 * - `multi-engine-coordination` §3 — the unified [IPlayerEngine] contract, the
 *   unified [EngineState] set, the unified error taxonomy, and the rule that
 *   playback state lives at the Controller, never at the engine.
 * - `three-layer-recovery` §2 — the error taxonomy (including HTTP 884 as a
 *   permanent provider refusal with zero retries) and the rule that
 *   classification happens at the engine boundary, before the machine sees it.
 * - `kotlin-api-design` — smallest public abstraction: one interface, one
 *   state flow, no engine type leaking to callers.
 *
 * Privacy: no user data (URLs, MACs, subscriptions) ever appears in a log
 * line, an error message, or a report. Sources are identified only by a
 * SHA-256 hash of the URL, computed in [StabilityCoordinator].
 */

/** The three user-selectable engines. mpv is the default. No AUTO,
 *  no automatic switching: the selected engine alone plays. */
enum class EngineId { MPV, VLC, EXO }

/**
 * Unified playback error, classified at the engine boundary.
 * [isPermanent] marks a refusal that also counts for the breaker.
 * Automatic retry (owner 2026-12-03) is controller-level, same
 * selected engine only; 884/885 and permanent refusals never retry.
 */
sealed class PlaybackError(val debugDetail: String) {
    /** Transient network trouble. */
    class TransientNetwork(detail: String = "") : PlaybackError(detail)
    /** HLS/DASH live edge moved past the position. */
    class BehindLiveWindow(detail: String = "") : PlaybackError(detail)
    /** Selected engine cannot decode the stream. */
    class Decoder(detail: String = "") : PlaybackError(detail)
    /** Selected engine crashed or froze. */
    class EngineCrash(detail: String = "") : PlaybackError(detail)
    /** Playlist/file not found, host unreachable, TLS failure. */
    class SourceDead(detail: String = "") : PlaybackError(detail)
    /**
     * HTTP 884 provider refusal. Permanent by policy, not by HTTP semantics:
     * zero retries at every layer, and it counts as a source failure for the
     * circuit breaker (coach decision 2026-12-01).
     */
    class ProviderRefusal884(detail: String = "") : PlaybackError(detail)
    /** Permanent 4xx (400/401/403 — not rate limit). */
    class Permanent4xx(val httpCode: Int, detail: String = "") : PlaybackError(detail)
    /** HTTP 429 rate limit. */
    class RateLimit429(detail: String = "") : PlaybackError(detail)
    /** HTTP 5xx server error: transient, retryable in same engine. */
    class Server5xx(val httpCode: Int, detail: String = "") : PlaybackError(detail)
    /** DRM-protected content no external engine can read: stop and explain. */
    class Drm(detail: String = "") : PlaybackError(detail)
    /** Selected engine not available in this build. */
    class EngineUnavailable(detail: String = "") : PlaybackError(detail)
    /** Anything unclassified in the selected engine. */
    class Unknown(detail: String = "") : PlaybackError(detail)

    val isPermanent: Boolean
        get() = this is ProviderRefusal884 || this is Permanent4xx || this is Drm

}

/**
 * Unified engine state. `Playing` means video is actually rendering
 * (first frame out / position advancing) — never just "the engine accepted
 * the item". This is what makes the preview clear its loading state after
 * an ExoPlayer → VLC fallback instead of staying black on "Chargement...".
 */
sealed interface EngineState {
    data object Idle : EngineState
    data object Preparing : EngineState
    data object Buffering : EngineState
    data object Playing : EngineState
    data object Paused : EngineState
    data class Error(val error: PlaybackError) : EngineState
    data object Ended : EngineState
    data object Released : EngineState
}

/**
 * Engine state after Media3 STATE_IDLE. Terminal Error/Released are
 * sticky: IDLE is the normal aftermath of a player error, not a new
 * prepare. Only an explicit prepare() moves Error back to Preparing.
 */
internal fun idleEngineState(current: EngineState): EngineState =
    if (current is EngineState.Error || current is EngineState.Released) {
        current
    } else {
        EngineState.Preparing
    }

/**
 * One selectable audio or subtitle track of the current stream, as
 * enumerated by the active engine. [id] is opaque and engine-specific
 * (only meaningful to the engine that produced it, only for the current
 * item). [label] is display text for the track menu ONLY — it can carry
 * stream-provided text, so it must never be logged or reported.
 * [language] is the stream's language code when the engine exposes one.
 */
data class EngineTrack(
    val id: String,
    val label: String,
    val language: String?,
    val selected: Boolean,
)

/**
 * The one contract every engine implements. Engines never know about each
 * other, never touch audio focus / MediaSession / notification (those live
 * at the Controller / host layer), and never hold state the Controller needs
 * to survive a new item (position, volume live at the Controller).
 */
interface IPlayerEngine {
    val id: EngineId

    /** Unified state. `Playing` is emitted only once video is rendering. */
    val state: StateFlow<EngineState>

    /**
     * Attach (or detach, with `null`) the video surface. The Controller owns
     * the single Surface and hands it to the active engine only; the old
     * engine is detached before the new one is attached.
     */
    fun attachSurface(surface: Surface?)

    /** Prepare [item] for playback, resuming VOD at [startPositionMs]. */
    fun prepare(item: PlaybackItem, startPositionMs: Long)

    fun play()
    fun pause()
    fun seekTo(positionMs: Long)

    /** 0–100, within the device volume range. */
    fun setVolumePercent(percent: Int)

    fun positionMs(): Long
    fun durationMs(): Long

    /** Real chapters carried by the current item; empty when unavailable. */
    fun chapters(): List<EngineChapter> = emptyList()

    /** Real audio tracks of the current item; empty when none/not ready. */
    fun audioTracks(): List<EngineTrack>

    /** Real subtitle tracks of the current item; empty when none/not ready. */
    fun subtitleTracks(): List<EngineTrack>

    /** Select the audio track with [id] (from [audioTracks]). */
    fun selectAudioTrack(id: String)

    /** Select the subtitle track with [id] (from [subtitleTracks]); `null` = subtitles off. */
    fun selectSubtitleTrack(id: String?)

    /**
     * Android audio session id of the engine's audio output, for attaching
     * audio effects (equalizer). 0 when the engine exposes none.
     */
    fun audioSessionId(): Int

    /**
     * Full release. Must be called on the Main thread: surface detach is
     * synchronous there, native teardown continues on a background thread.
     * After this call the engine must never be used again.
     */
    fun release()

    /**
     * Generic prepare-timeout diagnostics: enum/count/state values
     * only — never URL, title, host or account data.
     */
    fun prepareDiagnostic(): Map<String, String> = emptyMap()
}

/** User-Agent for every HTTP request of the ExoPlayer path (plan rule 12-b). */
internal const val VLC_USER_AGENT: String = com.aurumtv.app.VlcUserAgent.value
