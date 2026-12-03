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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.report.LiveStabilityProbe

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
 * - Failure verdict — automatic retry in the SAME selected engine
 *   (owner 2026-12-03, AutomaticRetryPolicy); no second source, no
 *   engine switching. [StabilityCoordinator] gives the final Fail.
 * - Timeshift is ACTIVE (owner 2026-12-02, 200 MB internal cap):
 *   live seek goes to the selected engine's timeshift window;
 *   resume still starts from the live edge.
 * - `kotlin-concurrency-and-flow` / `android-coroutines` — one owned
 *   scope (an explicit lifecycle: this controller), no GlobalScope,
 *   `MutableStateFlow` exposed read-only via `asStateFlow()`,
 *   `CancellationException` never swallowed, dispatchers injectable with
 *   defaults for tests.
 * - `media3-lifecycle-state` — acquire/release exactly once per host
 *   lifecycle: after [release] this controller is dead.
 *
 * Threading: everything runs on the Main dispatcher (engine callbacks
 * arrive on Main; ExoPlayer and libVLC are both driven from Main).
 * Audio
 * focus, MediaSession and notification are
 * owned by the host (Activity/service), not here — that is what lets a
 * second lightweight PlayerController instance be the preview player
 * without ever stealing focus from the main player.
 */
enum class EngineMode {
    MPV, VLC, EXO;

    companion object {
        /**
         * mpv is the default (owner 2026-12-02). Only an explicit
         * vlc/exo choice overrides it; auto/missing/invalid -> MPV.
         * There is no automatic switching between engines.
         */
        fun fromSetting(value: String?): EngineMode = when (value) {
            "vlc" -> VLC
            "exo" -> EXO
            else -> MPV
        }
    }
}

data class PlaybackItem @JvmOverloads constructor(
    val url: String,
    val title: String,
    val isLive: Boolean,
    /** Adjacent live URLs for forced-on preload; never reported. */
    val adjacentUrls: List<String> = emptyList(),
    /** Per-playlist User-Agent; null = VLC default. Never reported. */
    val userAgent: String? = null,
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

    private var engineMode: EngineMode = EngineMode.MPV
    private var volumePercent: Int = 100
    private var surface: Surface? = null
    private var subtitleView: SubtitleView? = null

    private var activeEngine: IPlayerEngine? = null
    private var currentItem: PlaybackItem? = null
    private var savedPositionMs: Long = 0L
    private var pausedByUser: Boolean = false

    private var playbackJob: Job? = null
    private var observerJob: Job? = null
    private var recoveryJob: Job? = null
    private var preloadJob: Job? = null
    private var autoSkipJob: Job? = null
    private val autoSkippedTypes = mutableSetOf<AutoSkipType>()

    private var playbackNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkLostDuringPlayback: Boolean = false
    /** Completed on network return to fast-track one pending retry. */
    private var retryWakeup: CompletableDeferred<Unit>? = null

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
        // a verdict in flight — and releases the old engine first.
        registerPlaybackNetworkCallback()
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        preloadJob?.cancel()
        autoSkipJob?.cancel()
        autoSkippedTypes.clear()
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
        // Live seek = Timeshift (active); VOD seek as usual.
        val engine = activeEngine ?: return
        engine.seekTo((engine.positionMs() + seconds * 1000).coerceAtLeast(0))
    }

    fun seekTo(positionMs: Long) {
        activeEngine?.seekTo(positionMs.coerceAtLeast(0))
    }

    /**
     * CDN probing + adjacent prefetch (owner 2026-12-02: keep and
     * activate). Bounded background fetch of neighbouring live
     * channels; metered/low-memory gate inside the support object.
     * URLs are never reported.
     */
    fun preloadAdjacent(urls: List<String>, userAgent: String? = null) {
        if (urls.isEmpty() || previewMode) return
        // Settings toggle truly gates the effect (owner feature 12).
        if (!com.aurumtv.app.settings.SettingsStore(appContext)
                .preloadNeighbors
        ) return
        preloadJob?.cancel()
        val engine = engineMode.name.lowercase()
        preloadJob = scope.launch(Dispatchers.IO) {
            StabilityNetworkSupport.prefetchAdjacent(
                appContext, urls, userAgent,
                bufferedMs = when (
                    com.aurumtv.app.settings.SettingsStore(appContext)
                        .bufferProfile
                ) {
                    "petit" -> 4_000L
                    "grand" -> 20_000L
                    "tres_grand" -> 30_000L
                    else -> 10_000L
                },
                engine = engine,
            )
        }
    }

    /** Applies from the NEXT playback, never mid-playback (plan §4). */
    fun setEngine(mode: EngineMode) {
        engineMode = mode
    }

    fun setVolumePercent(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        activeEngine?.setVolumePercent(volumePercent)
    }

    fun positionMs(): Long = activeEngine?.positionMs() ?: 0L

    fun durationMs(): Long = activeEngine?.durationMs() ?: 0L

    /** Measured stats (#148-151) from whichever engine is active. */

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
        unregisterPlaybackNetworkCallback()
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        preloadJob?.cancel()
        autoSkipJob?.cancel()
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
     * timeout (15 s VOD / 10 s live), which counts as an engine crash.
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
     * A prepare must not run without a video surface
     * (field 2026-12-02: prepared with surfaceAttached=false, the
     * first-frame deadline then gave up although the stream itself
     * was fine). The surface can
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

    private fun progressFingerprint(engine: IPlayerEngine): String =
        "${engine.positionMs()}|${engine.durationMs()}"

    /**
     * Attempts on the selected [engine] with automatic retry in the
     * SAME engine (owner 2026-12-03): bounded budget/backoff from
     * [AutomaticRetryPolicy], retryable classes only, 884/885 and
     * permanent refusals never retry, no second source/switching.
     * When [firstError] is given (mid-playback failure), that failure
     * is attempt 1 and retries re-prepare the same item/engine; VOD
     * resumes at the saved position, live at the live edge.
     * Cancellation: play()/release() cancel the owning job, so zap,
     * Back and preview stop abort a pending retry; a user pause
     * during backoff also stops it. Final failure reports once.
     */
    private suspend fun driveAttempts(
        item: PlaybackItem,
        engine: IPlayerEngine,
        engineId: EngineId,
        firstError: PlaybackError? = null,
    ) {
        var outcome: AttemptOutcome = if (firstError != null) {
            AttemptOutcome.Failed(firstError)
        } else {
            attemptOn(engine, item, resumePositionFor(item))
        }
        var attempt = 1
        var retryWindowStartMs: Long? = null
        while (outcome is AttemptOutcome.Failed &&
            AutomaticRetryPolicy.isRetryable(outcome.error) &&
            !pausedByUser && activeEngine === engine
        ) {
            val now = System.currentTimeMillis()
            val windowStart = retryWindowStartMs ?: now.also {
                retryWindowStartMs = it
            }
            val delayMs = AutomaticRetryPolicy.delayBeforeRetryMs(
                retryIndex = attempt,
                elapsedRetryWindowMs = now - windowStart,
            ) ?: break
            _state.value = PlayerState.Buffering
            // Single pending retry; network return fast-tracks it once.
            val wakeup = CompletableDeferred<Unit>()
            retryWakeup = wakeup
            withTimeoutOrNull(delayMs) { wakeup.await() }
            retryWakeup = null
            if (pausedByUser || activeEngine !== engine) break
            attempt++
            outcome = attemptOn(engine, item, resumePositionFor(item))
        }
        when (outcome) {
            is AttemptOutcome.Playing -> {
                appContext.recoveryPrefs().edit()
                    .remove("dead_${StabilityCoordinator.sourceKey(item.url)}")
                    .apply()
                coordinator.reportPlaying(item, engineId)
                preloadAdjacent(item.adjacentUrls, item.userAgent)
                startObserver(engine, item, engineId)
            }
            is AttemptOutcome.Ended -> {
                if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                _state.value = PlayerState.Ended
            }
            is AttemptOutcome.Failed -> {
                reportPlaybackFailure(engine, engineId, item, outcome.error)
                val decision = coordinator.reportError(
                    item, engineMode, engineId, outcome.error,
                )
                if (outcome.error is PlaybackError.SourceDead) {
                    maybeDeleteDeadSource(item)
                }
                LiveStabilityProbe.onGiveUp(appContext, engineId.name)
                ErrorReporter.reportEngineGiveUp(
                    appContext,
                    StabilityDecisionPolicy.formatGiveUpChain(
                        listOf(engineId.name to outcome.error.javaClass.simpleName),
                    ),
                    true,
                )
                if (!previewMode) ErrorReporter.clearPlaybackMarker(appContext)
                releaseActiveEngine()
                _state.value = PlayerState.Error(
                    (decision as? StabilityCoordinator.RecoveryDecision.Fail)
                        ?.message ?: "Lecture impossible",
                )
            }
        }
    }

    /**
     * Techniques 62/168: observe network loss/return during playback.
     * Loss only marks Buffering (last frame stays) and reports; the
     * return fast-tracks ONE already-pending same-engine retry
     * (owner 2026-12-03) and otherwise only reports.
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
                    val engine = activeEngine ?: return@launch
                    if (pausedByUser) return@launch
                    ErrorReporter.reportTechnical(
                        appContext, ErrorReporter.TYPE_NETWORK_ERROR,
                        "playback", "network-returned",
                        mapOf("engine" to engine.id.name),
                    )
                    retryWakeup?.complete(Unit)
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
        // Preview alone never deletes a source.
        if (previewMode) return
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
            ?: (error as? PlaybackError.Server5xx)?.httpCode
            ?: if (error is PlaybackError.ProviderRefusal884) 884
            else if (error is PlaybackError.RateLimit429) 429
            else null
        // ONE incident report per failure. The engine diagnostic (mimeKind,
        // lastPlayerErrorCode, codec/size for EXO;
        // vout/layout for VLC) rides here so a 3003 giveup is
        // distinguishable from a genuinely unsupported container.
        // Genuine failures still report exactly once, with screenshot;
        // The giveup report still follows a terminal failure.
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

    /** Mid-playback engine failure: the coordinator verdict ends it in Fail. */
    private fun handleEngineError(item: PlaybackItem, engineId: EngineId, error: PlaybackError) {
        if (recoveryJob?.isActive == true) return
        val engine = activeEngine ?: return
        if (!item.isLive) savedPositionMs = engine.positionMs()
        recoveryJob = scope.launch {
            observerJob?.cancel()
                driveAttempts(item, engine, engineId, firstError = error)
        }
    }

    /**
     * Chapter-only intro/credits skip. No guessed timestamps and no
     * live skipping; each type fires at most once per item. Chapter
     * titles are consumed locally and never logged or reported.
     */
    private fun startAutoSkip(engine: IPlayerEngine, item: PlaybackItem) {
        autoSkipJob?.cancel()
        if (previewMode || item.isLive) return
        autoSkipJob = scope.launch {
            var chapters: List<EngineChapter> = emptyList()
            var emptyChecks = 0
            val settings = com.aurumtv.app.settings.SettingsStore(appContext)
            while (activeEngine === engine && currentItem === item) {
                delay(500L)
                if (pausedByUser || _state.value !is PlayerState.Playing) continue
                if (!settings.skipIntro && !settings.skipCredits) continue
                if (chapters.isEmpty() && emptyChecks < 20) {
                    chapters = runCatching { engine.chapters() }
                        .getOrDefault(emptyList())
                    if (chapters.isEmpty()) emptyChecks++
                }
                if (chapters.isEmpty()) continue
                val segment = AutoSkipPolicy.segmentFor(
                    chapters = chapters,
                    positionMs = engine.positionMs(),
                    durationMs = engine.durationMs(),
                    isLive = item.isLive,
                    skipIntro = settings.skipIntro,
                    skipCredits = settings.skipCredits,
                    alreadySkipped = autoSkippedTypes,
                ) ?: continue
                autoSkippedTypes += segment.type
                engine.seekTo(segment.endMs)
            }
        }
    }

    /** Maps engine state to player state, and routes errors to the verdict. */
    private fun startObserver(engine: IPlayerEngine, item: PlaybackItem, engineId: EngineId) {
        startAutoSkip(engine, item)
        observerJob?.cancel()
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
    }

    // ---- helpers ----

    /** VOD resumes from the saved position; live always from the live edge. */
    private fun resumePositionFor(item: PlaybackItem): Long =
        if (item.isLive) 0L else savedPositionMs

    private fun createEngine(engineId: EngineId): IPlayerEngine {
        releaseActiveEngine() // golden rule: old engine fully released first
        try {
            val engine = when (engineId) {
                EngineId.MPV -> MpvEngine(appContext)
                EngineId.VLC -> VlcEngine(appContext)
                EngineId.EXO -> ExoEngine(appContext)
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
            engine.setVolumePercent(volumePercent)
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
    }
}


/** Pure first-frame deadline policy, unit-tested. */
internal fun shouldSuspendFirstFrameDeadline(
    pausedByUser: Boolean,
    surfaceWasValid: Boolean,
    surfaceValid: Boolean,
): Boolean = pausedByUser || (surfaceWasValid && !surfaceValid)
