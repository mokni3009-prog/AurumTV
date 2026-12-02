package com.aurumtv.app.player

import android.content.Context
import android.view.Surface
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
import kotlinx.coroutines.withTimeoutOrNull
import com.aurumtv.app.report.ErrorReporter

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
 * Threading: everything except the watchdog sampler runs on the Main
 * dispatcher (engine callbacks arrive on Main; ExoPlayer and libVLC are
 * both driven from Main). The sampler runs on [defaultDispatcher] and
 * reports back to Main. Audio focus, MediaSession and notification are
 * owned by the host (Activity/service), not here — that is what lets a
 * second lightweight PlayerController instance be the preview player
 * without ever stealing focus from the main player.
 */
enum class EngineMode { AUTO, EXO, VLC }

data class PlaybackItem(val url: String, val title: String, val isLive: Boolean)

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
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val appContext: Context = context.applicationContext

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val coordinator = StabilityCoordinator(appContext.recoveryPrefs())

    private val _state = MutableStateFlow<PlayerState>(PlayerState.Buffering)
    fun state(): StateFlow<PlayerState> = _state.asStateFlow()

    private var engineMode: EngineMode = EngineMode.AUTO
    private var volumeGainPercent: Int = 100
    private var surface: Surface? = null

    private var activeEngine: IPlayerEngine? = null
    private var currentItem: PlaybackItem? = null
    private var savedPositionMs: Long = 0L
    private var pausedByUser: Boolean = false

    private var playbackJob: Job? = null
    private var observerJob: Job? = null
    private var watchdogJob: Job? = null
    private var recoveryJob: Job? = null

    fun attachSurface(surface: Surface) {
        this.surface = surface
        activeEngine?.attachSurface(surface)
    }

    fun play(item: PlaybackItem) {
        // A new play() cancels everything of the previous item — including
        // a recovery in flight — and releases the old engine first.
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        watchdogJob?.cancel()
        releaseActiveEngine()
        currentItem = item
        savedPositionMs = 0L
        pausedByUser = false
        _state.value = PlayerState.Buffering
        playbackJob = scope.launch {
            ErrorReporter.setPhase("playing")
            ErrorReporter.markPlaybackStart(
                appContext, engineMode.name.lowercase(), item.isLive,
            )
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
                ErrorReporter.clearPlaybackMarker(appContext)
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

    fun release() {
        playbackJob?.cancel()
        recoveryJob?.cancel()
        observerJob?.cancel()
        watchdogJob?.cancel()
        releaseActiveEngine()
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
        engine.prepare(item, startPositionMs)
        val timeoutMs = if (item.isLive) PREPARE_TIMEOUT_LIVE_MS else PREPARE_TIMEOUT_VOD_MS
        val outcome = withTimeoutOrNull(timeoutMs) {
            engine.state.first {
                it is EngineState.Playing || it is EngineState.Error || it is EngineState.Ended
            }
        }
        return when (outcome) {
            is EngineState.Playing -> AttemptOutcome.Playing
            is EngineState.Error -> AttemptOutcome.Failed(outcome.error)
            is EngineState.Ended -> AttemptOutcome.Ended
            null -> AttemptOutcome.Failed(PlaybackError.EngineCrash("prepare-timeout"))
            else -> AttemptOutcome.Failed(PlaybackError.EngineCrash("unexpected-state"))
        }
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
        var outcome: AttemptOutcome = if (firstError != null) {
            AttemptOutcome.Failed(firstError)
        } else {
            attemptOn(currentEngine, item, resumePositionFor(item))
        }
        while (true) {
            when (outcome) {
                is AttemptOutcome.Playing -> {
                    coordinator.reportPlaying(item, currentEngineId)
                    startObserverAndWatchdog(currentEngine, item, currentEngineId)
                    return
                }
                is AttemptOutcome.Ended -> {
                    ErrorReporter.clearPlaybackMarker(appContext)
                    _state.value = PlayerState.Ended
                    return
                }
                is AttemptOutcome.Failed -> {
                    reportPlaybackFailure(currentEngineId, item, outcome.error)
                    when (val decision = coordinator.reportError(
                        item, engineMode, currentEngineId, outcome.error,
                    )) {
                        is StabilityCoordinator.LadderDecision.RetrySameEngine -> {
                            ErrorReporter.reportTechnical(
                                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                                "playback", "retry-same-engine",
                                mapOf(
                                    "engine" to currentEngineId.name,
                                    "delayMs" to decision.delayMs.toString(),
                                    "isLive" to item.isLive.toString(),
                                ),
                            )
                            delay(decision.delayMs)
                            outcome = attemptOn(
                                currentEngine, item, resumePositionFor(item),
                            )
                        }
                        is StabilityCoordinator.LadderDecision.TryEngine -> {
                            ErrorReporter.reportCoordSwitchFailed(
                                appContext, currentEngineId.name, decision.engine.name,
                                outcome.error.javaClass.simpleName,
                            )
                            currentEngineId = decision.engine
                            currentEngine = createEngine(currentEngineId)
                            outcome = attemptOn(
                                currentEngine, item, resumePositionFor(item),
                            )
                        }
                        is StabilityCoordinator.LadderDecision.Fail -> {
                            ErrorReporter.reportEngineGiveUp(
                                appContext,
                                "${currentEngineId.name}:${outcome.error.javaClass.simpleName}",
                                engineMode != EngineMode.AUTO,
                            )
                            ErrorReporter.clearPlaybackMarker(appContext)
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

    private fun reportPlaybackFailure(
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
        ErrorReporter.reportTechnical(
            appContext, ErrorReporter.TYPE_ENGINE_ERROR,
            "playback", "engine-failure",
            buildMap {
                put("engine", engineId.name)
                put("engineMode", engineMode.name)
                put("errorClass", error.javaClass.simpleName)
                put("detail", detail)
                put("isLive", item.isLive.toString())
                if (httpStatus != null) put("httpStatus", httpStatus.toString())
            },
        )
        if (httpStatus != null || error is PlaybackError.TransientNetwork) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_NETWORK_ERROR,
                "playback", "stream-network-failure",
                buildMap {
                    put("engine", engineId.name)
                    put("errorClass", error.javaClass.simpleName)
                    put("isLive", item.isLive.toString())
                    if (httpStatus != null) put("httpStatus", httpStatus.toString())
                },
            )
        }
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
        watchdogJob = scope.launch(defaultDispatcher) {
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
                        scope.launch {
                            if (activeEngine === engine) {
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
                                healthyMs += WATCHDOG_SAMPLE_MS
                                savedPositionMs = position
                                if (healthyMs >= HEALTHY_RESET_MS) {
                                    healthyMs = 0L
                                    detector.reset()
                                    scope.launch {
                                        coordinator.reportPlaying(item, engineId)
                                    }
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
            surface?.let { engine.attachSurface(it) }
            engine.setVolumeGain(volumeGainPercent)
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
    }
}
