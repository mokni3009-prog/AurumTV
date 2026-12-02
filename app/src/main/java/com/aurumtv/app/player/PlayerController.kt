package com.aurumtv.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.view.Surface
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.report.LiveStabilityProbe
import com.aurumtv.app.settings.SettingsStore
import kotlin.coroutines.resume

/**
 * The API the UI layer (`PlayerActivity`) consumes. This is the exact
 * contract agreed with the UI agent — do not change these signatures.
 *
 * Skills applied:
 * - `multi-engine-coordination` — one active engine at a time (a single
 *   `activeEngine` variable; lazy init; clean stop+release handover before
 *   the next engine starts; state lives here, never at the engine; the
 *   engine mode applies from the NEXT playback, never mid-playback;
 *   pinned mode never switches); snapshot (position/volume) re-applied to
 *   the next engine; live resumes from the live edge, VOD from the saved
 *   position.
 * - `three-layer-recovery` — the recovery loop only moves down the layers
 *   (L1 → L2 → FAILED); budgets reset on sustained healthy playback.
 * - `runtime-watchdogs` — [StallDetector] sampled on its own 2 s coroutine
 *   loop (never on player events), gated on "user wants playback" (a pause
 *   is never a stall); prepare/first-frame timeout 15 s VOD / 10 s live
 *   (W4); the watchdog only REPORTS — [StabilityCoordinator] decides.
 * - `media3-live-only-streaming` — live has no DVR window: seek is a
 *   no-op on live items, resume always snaps to the live edge.
 * - `kotlin-concurrency-and-flow` / `android-coroutines` — one owned
 *   scope (an explicit lifecycle: this controller), no GlobalScope,
 *   `MutableStateFlow` exposed read-only via `asStateFlow()`,
 *   `CancellationException` never swallowed, dispatchers injectable with
 *   defaults for tests.
 * - `media3-lifecycle-state` — acquire/release exactly once per host
 *   lifecycle: after [release] this controller is dead.
 *
 * Threading: everything, including the watchdog sampler, runs on the Main
 * dispatcher (engine callbacks arrive on Main; ExoPlayer and libVLC are
 * both driven from Main). The sampler only delays between samples; it
 * never blocks Main, and sampling ExoPlayer off its application thread
 * crashes with IllegalStateException (field reports 2026-12-02). Audio
 * focus, MediaSession and notification are
 * owned by the host (Activity/service), not here — that is what lets a
 * second lightweight PlayerController instance be the preview player
 * without ever stealing focus from the main player.
 */
enum class EngineMode {
    EXO, VLC;

    companion object {
        /** AUTO removed: only explicit VLC survives; auto/missing/invalid -> EXO. */
        fun fromSetting(value: String?): EngineMode =
            if (value == "vlc") VLC else EXO
    }
}

data class PlaybackItem @JvmOverloads constructor(
    val url: String,
    val title: String,
    val isLive: Boolean,
    /** Optional L3 failover source; null keeps every existing caller unchanged. */
    val alternateUrl: String? = null,
    /**
     * Lazy L3 source resolver (same channel, another enabled
     * profile). Invoked at most once, only after a non-permanent
     * failure, so primary playback is never delayed by the lookup.
     * The returned URL stays on-device and is never reported.
     */
    val alternateUrlProvider: (suspend () -> String?)? = null,
    /** Adjacent live URLs for forced-on preload; never reported. */
    val adjacentUrls: List<String> = emptyList(),
)

sealed interface PlayerState {
    data object Playing : PlayerState
    data object Paused : PlayerState
    data object Buffering : PlayerState
    data class Error(val message: String) : PlayerState
    data object Ended : PlayerState
}

class PlayerController(
    context: Context,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** Preview playback must not claim the full-player phase/marker. */
    private val previewMode: Boolean = false,
) {
    private val appContext: Context = context.applicationContext

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val coordinator = StabilityCoordinator(appContext.recoveryPrefs())

    private val _state = MutableStateFlow<PlayerState>(PlayerState.Buffering)
    fun state(): StateFlow<PlayerState> = _state.asStateFlow()

    private var engineMode: EngineMode = EngineMode.EXO
    private var volumeGainPercent: Int = 100
    private var surface: Surface? = null
    private var subtitleView: SubtitleView? = null

    private var activeEngine: IPlayerEngine? = null
    private var currentItem: PlaybackItem? = null
    private var savedPositionMs: Long = 0L
    private var pausedByUser: Boolean = false

    private var playbackJob: Job? = null
    private var observerJob: Job? = null
    private var watchdogJob: Job? = null
    private var recoveryJob: Job? = null
    private var preloadJob: Job? = null

    // Offline defer (coexist S3): bounded waits for the network to return.
    private var offlineDeferCount: Int = 0
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var playbackNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkLostDuringPlayback: Boolean = false

    init {
        WatchdogSupervisor.init(appContext)
    }

    fun attachSurface(surface: Surface) {
        if (!surface.isValid) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "surface-invalid-on-attach",
                mapOf("engine" to (activeEngine?.id?.name ?: "none")),
            )
            return
        }
        this.surface = surface
        activeEngine?.attachSurface(surface)
    }

    /**
     * The host surface died. Drop it immediately: retaining a destroyed
     * Surface and re-attaching it to the next engine produces audio
     * with a black picture. Only the matching surface is detached.
     */
    fun detachSurface(surface: Surface) {
        if (this.surface !== surface) return
        this.surface = null
        activeEngine?.attachSurface(null)
    }

    fun play(item: PlaybackItem) {
        // A new play() cancels everything of the previous item — including
        // a recovery in flight — and releases the old engine first.
        unregisterNetworkCallbackForDefer()
        registerPlaybackNetworkCallback()
        offlineDeferCount = 0
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        watchdogJob?.cancel()
        preloadJob?.cancel()
        releaseActiveEngine()
        currentItem = item
        savedPositionMs = 0L
        pausedByUser = false
        _state.value = PlayerState.Buffering
        playbackJob = scope.launch {
            if (!previewMode) {
                ErrorReporter.setPhase("playing")
                ErrorReporter.markPlaybackStart(
                    appContext, engineMode.name.lowercase(), item.isLive,
                )
            }
            val firstEngine = coordinator.beginPlayback(item, engineMode)
            if (firstEngine == null) {
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "playback", "circuit-breaker-open",
                    mapOf(
                        "engineMode" to engineMode.name,
                        "isLive" to item.isLive.toString(),
                    ),
                )
                if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                _state.value = PlayerState.Error(coordinator.breakerMessage(item))
                return@launch
            }
            driveAttempts(item, createEngine(firstEngine), firstEngine)
        }
    }

    fun pause() {
        if (_state.value !is PlayerState.Playing &&
            _state.value !is PlayerState.Buffering
        ) {
            return
        }
        val engine = activeEngine ?: return
        savedPositionMs = engine.positionMs()
        pausedByUser = true
        engine.pause()
        _state.value = PlayerState.Paused
    }

    fun resume() {
        if (_state.value !is PlayerState.Paused) return
        pausedByUser = false
        activeEngine?.play()
        // Honest transient state: the observer confirms Playing only once
        // the engine is rendering again.
        _state.value = PlayerState.Buffering
    }

    fun togglePlayPause() {
        when (_state.value) {
            is PlayerState.Playing -> pause()
            is PlayerState.Paused -> resume()
            else -> Unit
        }
    }

    fun seekBy(seconds: Long) {
        if (currentItem?.isLive == true) return // live-only: no DVR window
        val engine = activeEngine ?: return
        engine.seekTo((engine.positionMs() + seconds * 1000).coerceAtLeast(0))
    }

    fun seekTo(positionMs: Long) {
        if (currentItem?.isLive == true) return // live-only: no DVR window
        activeEngine?.seekTo(positionMs.coerceAtLeast(0))
    }

    /** Applies from the NEXT playback, never mid-playback (plan §4). */
    fun setEngine(mode: EngineMode) {
        engineMode = mode
    }

    fun setVolumeGain(percent: Int) {
        volumeGainPercent = percent.coerceIn(0, 200)
        activeEngine?.setVolumeGain(volumeGainPercent)
    }

    fun positionMs(): Long = activeEngine?.positionMs() ?: 0L

    fun durationMs(): Long = activeEngine?.durationMs() ?: 0L

    /** Measured stats (#148-151) from whichever engine is active. */
    fun statsSnapshot(): StabilityMissingPolicy.StatsSnapshot =
        when (val engine = activeEngine) {
            is ExoEngine -> engine.statsSnapshot()
            is VlcEngine -> engine.statsSnapshot()
            else -> StabilityMissingPolicy.StatsSnapshot(
                engine = engine?.id?.name ?: "none",
                capturedAtMs = System.currentTimeMillis(),
            )
        }

    /**
     * Adjacent/fast-zap preload (#14/#15/#63/#147) is retained but
     * its optional direct network egress is suspended until the
     * owner chooses an intermediary/VPN/proxy. StabilityNetworkSupport
     * therefore performs no request in this build.
     */
    fun preloadAdjacent(urls: List<String>) {
        if (previewMode || urls.isEmpty()) return
        preloadJob?.cancel()
        val engine = activeEngine?.id?.name ?: engineMode.name
        preloadJob = scope.launch(Dispatchers.IO) {
            runCatching {
                StabilityNetworkSupport.prefetchAdjacent(
                    appContext, urls, bufferedMs = 10_000L, engine = engine,
                )
            }
        }
    }

    // ---- audio / subtitle tracks (passthrough to the active engine) ----

    /** Real audio tracks of the current item; empty when none/not ready. */
    fun audioTracks(): List<EngineTrack> = activeEngine?.audioTracks() ?: emptyList()

    /** Real subtitle tracks of the current item; empty when none/not ready. */
    fun subtitleTracks(): List<EngineTrack> = activeEngine?.subtitleTracks() ?: emptyList()

    fun selectAudioTrack(id: String) {
        activeEngine?.selectAudioTrack(id)
    }

    /** [id] from [subtitleTracks]; `null` = subtitles off. */
    fun selectSubtitleTrack(id: String?) {
        activeEngine?.selectSubtitleTrack(id)
    }

    /** Audio session id for effects attach; 0 when the engine exposes none (VLC). */
    fun audioSessionId(): Int = activeEngine?.audioSessionId() ?: 0

    /**
     * Attach (or detach, with `null`) the host's subtitle overlay. Stored
     * here and re-applied to every newly created engine: ExoPlayer draws
     * cues into it, VLC renders subtitles natively and ignores it.
     */
    fun attachSubtitleView(view: SubtitleView?) {
        subtitleView = view
        (activeEngine as? ExoEngine)?.setSubtitleView(view)
    }

    fun release() {
        unregisterNetworkCallbackForDefer()
        unregisterPlaybackNetworkCallback()
        offlineDeferCount = 0
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        watchdogJob?.cancel()
        preloadJob?.cancel()
        releaseActiveEngine()
        subtitleView = null
        currentItem = null
        scope.cancel()
    }

    // ---- playback driving ----

    private sealed interface AttemptOutcome {
        data object Playing : AttemptOutcome
        data class Failed(val error: PlaybackError) : AttemptOutcome
        data object Ended : AttemptOutcome
    }

    /**
     * One attempt on one engine: prepare, then wait for Playing (video
     * actually rendering), Error, or Ended — or the prepare/first-frame
     * timeout (W4: 15 s VOD / 10 s live), which counts as an engine crash.
     */
    private suspend fun attemptOn(
        engine: IPlayerEngine,
        item: PlaybackItem,
        startPositionMs: Long,
    ): AttemptOutcome {
        // Per-engine monitor: report the actual selected engine.
        LiveStabilityProbe.onPlaybackStart(appContext, engine.id.name, item.isLive)
        awaitSurfaceBeforePrepare(item)
        engine.prepare(item, startPositionMs)
        val outcome = waitForFirstFrame(engine, item)
        return when (outcome) {
            is EngineState.Playing -> AttemptOutcome.Playing
            is EngineState.Error -> AttemptOutcome.Failed(outcome.error)
            is EngineState.Ended -> AttemptOutcome.Ended
            null -> {
                WatchdogSupervisor.record(WatchdogSupervisor.W4)
                val diagnostic = runCatching { engine.prepareDiagnostic() }
                    .getOrDefault(emptyMap())
                // Audio-only technique failure only on evidence of
                // audio actually playing without a video frame.
                if (diagnostic["audioPlaying"] == "true") {
                    LiveStabilityProbe.onAudioOnly(appContext, engine.id.name)
                }
                if (StabilityDecisionPolicy.shouldReportNoRenderedFrame(
                        attemptStillActive = activeEngine === engine,
                        surfaceAttached = surface?.isValid == true,
                    )
                ) ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "no-rendered-video-frame",
                    buildMap {
                        put("engine", engine.id.name)
                        put("expected", "rendered-video-frame")
                        put("actual", engine.state.value.javaClass.simpleName)
                        put("surfaceAttached", (surface?.isValid == true).toString())
                        put("live", item.isLive.toString())
                        put("preview", previewMode.toString())
                        putAll(diagnostic)
                    },
                )
                // A prepare stall is not proof of an engine crash:
                // network/container/load-retry evidence lives in the
                // diagnostic. Unknown never switches engine.
                AttemptOutcome.Failed(PlaybackError.Unknown("prepare-timeout"))
            }
            else -> AttemptOutcome.Failed(PlaybackError.EngineCrash("unexpected-state"))
        }
    }

    /**
     * A recovery retry must not prepare without a video surface
     * (field 2026-12-02: mid-playback TransientNetwork, retry
     * prepared with surfaceAttached=false, first-frame deadline then
     * gave up although the stream itself was fine). The surface can
     * be temporarily destroyed (background return / recreation);
     * attachSurface() forwards the recreated surface to the active
     * engine, so wait bounded for it instead of burning the attempt.
     * On timeout prepare proceeds as before and the engine reports
     * surface-missing honestly.
     */
    private suspend fun awaitSurfaceBeforePrepare(item: PlaybackItem) {
        if (surface?.isValid == true) return
        val deadlineMs = StabilityDecisionPolicy.surfaceWaitDeadlineMs(item.isLive)
        var waitedMs = 0L
        while (surface?.isValid != true && waitedMs < deadlineMs) {
            delay(250L)
            waitedMs += 250L
        }
    }

    private suspend fun waitForFirstFrame(
        engine: IPlayerEngine,
        item: PlaybackItem,
    ): EngineState? {
        val startedAt = System.currentTimeMillis()
        var suspendedMs = 0L
        var lastProgressElapsed = -1L
        var fingerprint = progressFingerprint(engine)
        val surfaceWasValid = surface?.isValid == true
        while (true) {
            val state = engine.state.value
            if (state is EngineState.Playing || state is EngineState.Error ||
                state is EngineState.Ended
            ) return state
            val elapsed = System.currentTimeMillis() - startedAt - suspendedMs
            val deadline = StabilityDecisionPolicy.firstFrameDeadlineMs(
                item.isLive, elapsed, lastProgressElapsed,
            )
            if (elapsed >= deadline) return null
            val suspendStartedAt = System.currentTimeMillis()
            delay(250L)
            if (shouldSuspendFirstFrameDeadline(
                    pausedByUser = pausedByUser,
                    surfaceWasValid = surfaceWasValid,
                    surfaceValid = surface?.isValid == true,
                )
            ) {
                // A user pause or a detached surface is not a
                // prepare failure: do not burn the first-frame
                // deadline while rendering is intentionally or
                // physically impossible.
                suspendedMs += System.currentTimeMillis() - suspendStartedAt
                continue
            }
            val next = progressFingerprint(engine)
            if (next != fingerprint) {
                fingerprint = next
                lastProgressElapsed =
                    System.currentTimeMillis() - startedAt - suspendedMs
            }
        }
    }

    private fun progressFingerprint(engine: IPlayerEngine): String {
        val stats = when (engine) {
            is ExoEngine -> runCatching { engine.statsSnapshot() }.getOrNull()
            is VlcEngine -> runCatching { engine.statsSnapshot() }.getOrNull()
            else -> null
        }
        return listOf(
            engine.positionMs(), engine.durationMs(),
            stats?.bufferedMs ?: -1L,
            stats?.width ?: -1, stats?.height ?: -1,
        ).joinToString("|")
    }

    /**
     * The recovery loop. Starts with an attempt on [engine]; on failure it
     * asks the coordinator and either retries the same engine (L1), hands
     * over to the next engine (L2), or fails with a clear message. When
     * [firstError] is given (mid-playback failure reported by the observer
     * or the watchdog), the loop starts from the coordinator's verdict for
     * that error instead of a fresh attempt.
     */
    private suspend fun driveAttempts(
        item: PlaybackItem,
        engine: IPlayerEngine,
        engineId: EngineId,
        firstError: PlaybackError? = null,
    ) {
        var currentEngine = engine
        var currentEngineId = engineId
        // activeItem changes only on L3 failover (alternateUrl consumed).
        var activeItem = item
        var alternateResolutionAttempts = 0
        var alternateResolutionOutcome = "not-attempted"
        // Attempt ledger: every engine failure in order, for the
        // giveup chain (never only the final engine).
        val attemptLedger = mutableListOf<Pair<String, String>>()
        var outcome: AttemptOutcome = if (firstError != null) {
            AttemptOutcome.Failed(firstError)
        } else {
            attemptOn(currentEngine, activeItem, resumePositionFor(activeItem))
        }
        while (true) {
            when (outcome) {
                is AttemptOutcome.Playing -> {
                    clearOfflineDefer()
                    appContext.recoveryPrefs().edit()
                        .remove("dead_${StabilityCoordinator.sourceKey(activeItem.url)}")
                        .apply()
                    coordinator.reportPlaying(activeItem, currentEngineId)
                    preloadAdjacent(activeItem.adjacentUrls)
                    startObserverAndWatchdog(currentEngine, activeItem, currentEngineId)
                    return
                }
                is AttemptOutcome.Ended -> {
                    clearOfflineDefer()
                    if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                    _state.value = PlayerState.Ended
                    return
                }
                is AttemptOutcome.Failed -> {
                    attemptLedger += currentEngineId.name to
                        outcome.error.javaClass.simpleName
                    reportPlaybackFailure(currentEngine, currentEngineId, activeItem, outcome.error)
                    // Coexist S3: offline + resume-after-cut on → defer
                    // instead of burning the recovery ladder (see
                    // deferUntilNetworkReturns). Checked before the
                    // coordinator so budgets stay intact while offline.
                    if (shouldDeferOffline(outcome.error)) {
                        outcome = deferUntilNetworkReturns(
                            activeItem, currentEngine, currentEngineId, outcome.error,
                        )
                        continue
                    }
                    if (activeItem.alternateUrl.isNullOrBlank() &&
                        activeItem.alternateUrlProvider != null &&
                        alternateResolutionAttempts < 2 &&
                        alternateResolutionOutcome != "no-match" &&
                        outcome.error !is PlaybackError.ProviderRefusal884 &&
                        outcome.error !is PlaybackError.Drm
                    ) {
                        // Resolve before the coordinator verdict (L3
                        // needs the URL present); a timeout/error may
                        // re-resolve once on the next failure instead
                        // of silently losing L3 for the whole item.
                        alternateResolutionAttempts++
                        val provider = activeItem.alternateUrlProvider
                        var timedOut = false
                        val resolved = try {
                            withTimeoutOrNull(3_000L) {
                                listOf(provider?.invoke())
                            }.also { if (it == null) timedOut = true }
                                ?.firstOrNull()
                        } catch (t: Throwable) {
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            alternateResolutionOutcome = "error"
                            null
                        }
                        when {
                            !resolved.isNullOrBlank() &&
                                resolved != activeItem.url -> {
                                alternateResolutionOutcome = "found"
                                activeItem = activeItem.copy(alternateUrl = resolved)
                                currentItem = activeItem
                            }
                            alternateResolutionOutcome != "error" ->
                                alternateResolutionOutcome =
                                    if (timedOut) "timeout"
                                    else "no-match"
                        }
                    }
                    when (val decision = coordinator.reportError(
                        activeItem, engineMode, currentEngineId, outcome.error,
                    )) {
                        is StabilityCoordinator.LadderDecision.RetrySameEngine -> {
                            // Informational aggregate, not an error:
                            // retrying the selected engine is the
                            // recovery working as designed. The
                            // engine-failure report already carries
                            // the incident and screenshot.
                            ErrorReporter.reportTechnical(
                                appContext, ErrorReporter.TYPE_STABILITY_STATUS,
                                "playback", "retry-same-engine",
                                mapOf(
                                    "engine" to currentEngineId.name,
                                    "delayMs" to decision.delayMs.toString(),
                                    "isLive" to activeItem.isLive.toString(),
                                    "classification" to "informational",
                                ),
                                attachScreenshot = false,
                            )
                            delay(decision.delayMs)
                            outcome = attemptOn(
                                currentEngine, activeItem, resumePositionFor(activeItem),
                            )
                        }
                        is StabilityCoordinator.LadderDecision.TryAlternate -> {
                            // L3 failover: play the alternate source once.
                            // alternateUrl is consumed (null on the retry
                            // item) so it can never loop; VOD position is
                            // preserved, live resumes at the live edge.
                            WatchdogSupervisor.record(WatchdogSupervisor.W5)
                            val alternateUrl = activeItem.alternateUrl
                            if (alternateUrl.isNullOrBlank()) {
                                if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                                releaseActiveEngine()
                                _state.value = PlayerState.Error(
                                    StabilityCoordinator.USER_MESSAGE_GENERIC,
                                )
                                return
                            }
                            // Privacy rule: no optional direct CDN
                            // probe before L3. The approved alternate
                            // feature itself is retained; probing is
                            // suspended until an intermediary is chosen.
                            when (
                                StabilityMissingPolicy.alternateKind(
                                    activeItem.url, alternateUrl,
                                )
                            ) {
                                StabilityMissingPolicy.AlternateKind.HLS ->
                                    LiveStabilityProbe.markActive(
                                        appContext, 91, currentEngineId.name,
                                    )
                                StabilityMissingPolicy.AlternateKind.TS ->
                                    LiveStabilityProbe.markActive(
                                        appContext, 92, currentEngineId.name,
                                    )
                                StabilityMissingPolicy.AlternateKind.HOST,
                                StabilityMissingPolicy.AlternateKind.ORIGIN -> {
                                    LiveStabilityProbe.markActive(
                                        appContext, 93, currentEngineId.name,
                                    )
                                    LiveStabilityProbe.markActive(
                                        appContext, 177, currentEngineId.name,
                                    )
                                    LiveStabilityProbe.markActive(
                                        appContext, 215, currentEngineId.name,
                                    )
                                }
                                StabilityMissingPolicy.AlternateKind.OTHER -> Unit
                            }
                            if (!activeItem.isLive) {
                                savedPositionMs = maxOf(
                                    savedPositionMs, currentEngine.positionMs(),
                                )
                            }
                            val alternateItem = activeItem.copy(
                                url = alternateUrl, alternateUrl = null,
                                alternateUrlProvider = null,
                            )
                            ErrorReporter.reportTechnical(
                                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                                "playback", "l3-failover",
                                mapOf(
                                    "engine" to currentEngineId.name,
                                    "isLive" to activeItem.isLive.toString(),
                                    "errorClass" to outcome.error.javaClass.simpleName,
                                ),
                            )
                            val firstEngine = coordinator.beginPlayback(
                                alternateItem, engineMode,
                            )
                            if (firstEngine == null) {
                                ErrorReporter.reportTechnical(
                                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                                    "playback", "circuit-breaker-open",
                                    mapOf(
                                        "engineMode" to engineMode.name,
                                        "isLive" to alternateItem.isLive.toString(),
                                    ),
                                )
                                if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                                releaseActiveEngine()
                                _state.value = PlayerState.Error(
                                    coordinator.breakerMessage(alternateItem),
                                )
                                return
                            }
                            activeItem = alternateItem
                            currentItem = alternateItem
                            currentEngineId = firstEngine
                            currentEngine = createEngine(currentEngineId)
                            outcome = attemptOn(
                                currentEngine, activeItem, resumePositionFor(activeItem),
                            )
                        }
                        is StabilityCoordinator.LadderDecision.Fail -> {
                            if (outcome.error is PlaybackError.SourceDead) {
                                maybeDeleteDeadSource(activeItem)
                            }
                            // Give-up probe for the selected engine
                            // only; there is no engine ladder.
                            LiveStabilityProbe.onGiveUp(
                                appContext, currentEngineId.name,
                            )
                            if (activeItem.alternateUrl.isNullOrBlank() &&
                                outcome.error !is PlaybackError.ProviderRefusal884 &&
                                outcome.error !is PlaybackError.Drm
                            ) {
                                ErrorReporter.reportTechnical(
                                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                                    "playback", "l3-unavailable",
                                    mapOf(
                                        "reason" to when {
                                            activeItem.alternateUrlProvider == null ->
                                                "no-provider"
                                            else -> alternateResolutionOutcome
                                        },
                                        "errorClass" to
                                            outcome.error.javaClass.simpleName,
                                        "isLive" to activeItem.isLive.toString(),
                                        "preview" to previewMode.toString(),
                                    ),
                                    attachScreenshot = false,
                                )
                            }
                            ErrorReporter.reportEngineGiveUp(
                                appContext,
                                StabilityDecisionPolicy.formatGiveUpChain(
                                    attemptLedger,
                                ),
                                attemptLedger.map { it.first }
                                    .distinct().size <= 1,
                            )
                            if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                            // Final failure: free the surface/audio now so a
                            // dead engine never holds them past the message.
                            releaseActiveEngine()
                            _state.value = PlayerState.Error(decision.message)
                            return
                        }
                    }
                }
            }
        }
    }

    /**
     * Techniques 62/168: observe network loss/return during playback.
     * Loss only marks Buffering (last frame stays); return re-prepares
     * through the coordinator's bounded same-engine retry, never a loop.
     */
    private fun registerPlaybackNetworkCallback() {
        if (playbackNetworkCallback != null) return
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                scope.launch {
                    if (currentItem == null || pausedByUser) return@launch
                    networkLostDuringPlayback = true
                    if (_state.value is PlayerState.Playing) {
                        _state.value = PlayerState.Buffering
                    }
                    ErrorReporter.reportTechnical(
                        appContext, ErrorReporter.TYPE_NETWORK_ERROR,
                        "playback", "network-lost",
                        mapOf("engine" to (activeEngine?.id?.name ?: "none")),
                    )
                }
            }

            override fun onAvailable(network: Network) {
                scope.launch {
                    if (!networkLostDuringPlayback) return@launch
                    networkLostDuringPlayback = false
                    val item = currentItem ?: return@launch
                    val engine = activeEngine ?: return@launch
                    if (pausedByUser) return@launch
                    ErrorReporter.reportTechnical(
                        appContext, ErrorReporter.TYPE_NETWORK_ERROR,
                        "playback", "network-returned",
                        mapOf("engine" to engine.id.name),
                    )
                    handleEngineError(
                        item, engine.id, PlaybackError.TransientNetwork(),
                    )
                }
            }
        }
        playbackNetworkCallback = callback
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
        }
    }

    private fun unregisterPlaybackNetworkCallback() {
        val callback = playbackNetworkCallback ?: return
        playbackNetworkCallback = null
        networkLostDuringPlayback = false
        runCatching {
            appContext.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(callback)
        }
    }

    /**
     * Dead-source deletion, narrowly: three consecutive SourceDead
     * verdicts for the exact same source, then delete only rows with
     * that exact URL. 884/4xx/network/decoder never delete.
     */
    private fun maybeDeleteDeadSource(item: PlaybackItem) {
        val prefs = appContext.recoveryPrefs()
        val key = "dead_${StabilityCoordinator.sourceKey(item.url)}"
        val count = prefs.getInt(key, 0) + 1
        if (count < 3) {
            prefs.edit().putInt(key, count).apply()
            return
        }
        prefs.edit().remove(key).apply()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val deleted = com.aurumtv.app.data.ContentStore(
                    com.aurumtv.app.data.AppDatabase.build(appContext),
                ).deleteDeadSource(item.url)
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "playback", "dead-source-deleted",
                    mapOf(
                        "deletedRows" to deleted.toString(),
                        "isLive" to item.isLive.toString(),
                    ),
                )
            }
        }
    }

    // ---- offline defer (coexist S3) ----

    /**
     * Defer instead of failing when the failure looks like a network cut
     * (TransientNetwork/Unknown), the device is actually offline, the
     * resume-after-network-cut setting is on, and the defer budget
     * (max [MAX_OFFLINE_DEFERS] per play) is not exhausted. Setting off
     * or device online → fail exactly as before, via the coordinator.
     */
    private fun shouldDeferOffline(error: PlaybackError): Boolean {
        if (error !is PlaybackError.TransientNetwork &&
            error !is PlaybackError.Unknown
        ) {
            return false
        }
        if (offlineDeferCount >= MAX_OFFLINE_DEFERS) return false
        if (!SettingsStore(appContext).resumeAfterNetworkCut) return false
        return isDeviceOffline()
    }

    /** Offline = no active network, or it has no NET_CAPABILITY_INTERNET. */
    private fun isDeviceOffline(): Boolean {
        return try {
            val connectivityManager =
                appContext.getSystemService(ConnectivityManager::class.java)
                    ?: return false
            val network = connectivityManager.activeNetwork ?: return true
            val capabilities = connectivityManager.getNetworkCapabilities(network)
                ?: return true
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            false // Cannot tell: fail as today, never defer blindly.
        }
    }

    /**
     * Wait (state Buffering) for connectivity to return, then retry the
     * same item once on the same engine. One retry per reconnect; the
     * caller re-checks [shouldDeferOffline] if that retry also fails
     * offline, bounded by [MAX_OFFLINE_DEFERS]. Cancellation (play() /
     * release()) unregisters the callback via invokeOnCancellation.
     */
    private suspend fun deferUntilNetworkReturns(
        item: PlaybackItem,
        engine: IPlayerEngine,
        engineId: EngineId,
        error: PlaybackError,
    ): AttemptOutcome {
        offlineDeferCount++
        _state.value = PlayerState.Buffering
        ErrorReporter.reportTechnical(
            appContext, ErrorReporter.TYPE_NETWORK_ERROR,
            "playback", "offline-defer",
            mapOf(
                "engine" to engineId.name,
                "errorClass" to error.javaClass.simpleName,
                "deferCount" to offlineDeferCount.toString(),
                "isLive" to item.isLive.toString(),
            ),
        )
        awaitNetworkAvailableForDefer()
        unregisterNetworkCallbackForDefer()
        _state.value = PlayerState.Buffering
        return attemptOn(engine, item, resumePositionFor(item))
    }

    private suspend fun awaitNetworkAvailableForDefer() {
        suspendCancellableCoroutine { continuation ->
            val connectivityManager =
                appContext.getSystemService(ConnectivityManager::class.java)
            if (connectivityManager == null) {
                if (continuation.isActive) continuation.resume(Unit)
                return@suspendCancellableCoroutine
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
            networkCallback = callback
            continuation.invokeOnCancellation { unregisterNetworkCallbackForDefer() }
            try {
                connectivityManager.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    callback,
                )
            } catch (throwable: Throwable) {
                // Registration failed: retry now rather than hang forever.
                if (networkCallback === callback) networkCallback = null
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_NETWORK_ERROR,
                    "playback", "offline-defer-register-failed",
                    mapOf("errorClass" to throwable.javaClass.simpleName),
                )
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }

    private fun unregisterNetworkCallbackForDefer() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            appContext.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(callback)
        } catch (_: Throwable) {
            // Already unregistered.
        }
    }

    /** Success/ended: no defer pending, budget restored for the next cut. */
    private fun clearOfflineDefer() {
        unregisterNetworkCallbackForDefer()
        offlineDeferCount = 0
    }

    private fun reportPlaybackFailure(
        engine: IPlayerEngine,
        engineId: EngineId,
        item: PlaybackItem,
        error: PlaybackError,
    ) {
        val detail = error.debugDetail
            .takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,64}")) }
            ?: "generic"
        val httpStatus = (error as? PlaybackError.Permanent4xx)?.httpCode
            ?: if (error is PlaybackError.ProviderRefusal884) 884
            else if (error is PlaybackError.RateLimit429) 429
            else null
        // ONE incident report per failure (2026-12-02 batch: each
        // TransientNetwork produced engine-failure +
        // stream-network-failure copy + retry-same-engine = 3 reports
        // for one event). The engine diagnostic (mimeKind,
        // reinterpreted, lastPlayerErrorCode, codec/size for EXO;
        // vout/layout for VLC) rides here so a 3003 giveup is
        // distinguishable from a genuinely unsupported container.
        // Genuine failures still report exactly once, with screenshot;
        // giveup/L3 reports still follow a terminal failure.
        val diagnostic = runCatching { engine.prepareDiagnostic() }
            .getOrDefault(emptyMap())
        ErrorReporter.reportTechnical(
            appContext, ErrorReporter.TYPE_ENGINE_ERROR,
            "playback", "engine-failure",
            buildMap {
                put("engine", engineId.name)
                put("engineMode", engineMode.name)
                put("errorClass", error.javaClass.simpleName)
                put("detail", detail)
                put("isLive", item.isLive.toString())
                put("preview", previewMode.toString())
                put("extensionClass", extensionClass(item.url))
                if (httpStatus != null) put("httpStatus", httpStatus.toString())
                putAll(diagnostic)
            },
        )
    }

    /** Mid-playback engine failure: one recovery at a time, decided by the coordinator. */
    private fun handleEngineError(item: PlaybackItem, engineId: EngineId, error: PlaybackError) {
        if (recoveryJob?.isActive == true) return
        val engine = activeEngine ?: return
        recoveryJob = scope.launch {
            observerJob?.cancel()
            watchdogJob?.cancel()
            driveAttempts(item, engine, engineId, firstError = error)
        }
    }

    /** Maps engine state to player state, and routes errors into recovery. */
    private fun startObserverAndWatchdog(engine: IPlayerEngine, item: PlaybackItem, engineId: EngineId) {
        observerJob?.cancel()
        watchdogJob?.cancel()
        observerJob = scope.launch {
            engine.state.collect { engineState ->
                // Ignore states from an engine that is no longer active.
                if (activeEngine !== engine) return@collect
                when (engineState) {
                    is EngineState.Playing -> _state.value = PlayerState.Playing
                    is EngineState.Paused -> _state.value = PlayerState.Paused
                    is EngineState.Buffering,
                    is EngineState.Preparing -> _state.value = PlayerState.Buffering
                    is EngineState.Ended -> _state.value = PlayerState.Ended
                    is EngineState.Error -> handleEngineError(item, engineId, engineState.error)
                    else -> Unit
                }
            }
        }
        watchdogJob = scope.launch(mainDispatcher) {
            val detector = StallDetector()
            var healthyMs = 0L
            var lastPositionMs = -1L
            while (true) {
                delay(WATCHDOG_SAMPLE_MS)
                val current = activeEngine ?: break
                if (current !== engine) break
                val position = current.positionMs()
                val engineState = current.state.value
                val sampleState = when (engineState) {
                    is EngineState.Playing -> StallDetector.SampleState.PLAYING
                    is EngineState.Buffering,
                    is EngineState.Preparing -> StallDetector.SampleState.BUFFERING
                    else -> StallDetector.SampleState.PAUSED
                }
                val verdict = detector.sample(position, sampleState, !pausedByUser)
                when (verdict) {
                    StallDetector.Verdict.FROZEN,
                    StallDetector.Verdict.BUFFERING_WEDGED -> {
                        WatchdogSupervisor.record(
                            if (verdict == StallDetector.Verdict.FROZEN) {
                                WatchdogSupervisor.W1
                            } else {
                                WatchdogSupervisor.W3
                            },
                        )
                        scope.launch {
                            if (activeEngine === engine) {
                                LiveStabilityProbe.onStall(appContext, engineId.name)
                                ErrorReporter.reportEngineHang(
                                    appContext, engineId.name,
                                    if (item.isLive) "live" else "vod",
                                    verdict.name.lowercase(),
                                )
                                handleEngineError(
                                    item, engineId,
                                    PlaybackError.EngineCrash("watchdog-$verdict"),
                                )
                            }
                        }
                        break
                    }
                    StallDetector.Verdict.HEALTHY -> {
                        if (sampleState == StallDetector.SampleState.PLAYING) {
                            if (lastPositionMs >= 0 && position != lastPositionMs) {
                                if (item.isLive) LiveStabilityProbe.onHealthyLiveSample()
                                healthyMs += WATCHDOG_SAMPLE_MS
                                savedPositionMs = position
                                if (healthyMs >= HEALTHY_RESET_MS) {
                                    healthyMs = 0L
                                    detector.reset()
                                    coordinator.reportPlaying(item, engineId)
                                }
                            } else {
                                healthyMs = 0L
                            }
                            lastPositionMs = position
                        }
                    }
                }
            }
        }
    }

    // ---- helpers ----

    /** VOD resumes from the saved position; live always from the live edge. */
    private fun resumePositionFor(item: PlaybackItem): Long =
        if (item.isLive) 0L else savedPositionMs

    private fun createEngine(engineId: EngineId): IPlayerEngine {
        releaseActiveEngine() // golden rule: old engine fully released first
        try {
            val engine = when (engineId) {
                EngineId.EXO -> ExoEngine(appContext)
                EngineId.VLC -> VlcEngine(appContext)
            }
            activeEngine = engine
            val validSurface = surface?.takeIf { it.isValid }
            if (surface != null && validSurface == null) {
                surface = null
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "surface-invalid-on-engine-create",
                    mapOf("engine" to engineId.name),
                )
            }
            validSurface?.let { engine.attachSurface(it) }
            engine.setVolumeGain(volumeGainPercent)
            (engine as? ExoEngine)?.setSubtitleView(subtitleView)
            return engine
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "playback", "create-engine", throwable,
                mapOf("engine" to engineId.name),
            )
            throw throwable
        }
    }

    private fun releaseActiveEngine() {
        val engine = activeEngine
        activeEngine = null
        try {
            engine?.release()
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "playback", "release-engine", throwable,
            )
        }
    }

    companion object {
        private const val PREPARE_TIMEOUT_VOD_MS: Long = 15_000L
        private const val PREPARE_TIMEOUT_LIVE_MS: Long = 10_000L
        private const val WATCHDOG_SAMPLE_MS: Long = 2_000L
        private const val HEALTHY_RESET_MS: Long = 30_000L
        private const val MAX_OFFLINE_DEFERS: Int = 5
    }
}


/** Pure first-frame deadline policy, unit-tested. */
internal fun shouldSuspendFirstFrameDeadline(
    pausedByUser: Boolean,
    surfaceWasValid: Boolean,
    surfaceValid: Boolean,
): Boolean = pausedByUser || (surfaceWasValid && !surfaceValid)
