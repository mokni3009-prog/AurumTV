package com.aurumtv.app.player

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.Surface
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MpvPlayerEvent
import dev.jdtech.mpv.booleanPropertyFlow
import dev.jdtech.mpv.doublePropertyFlow
import dev.jdtech.mpv.eventFlow
import dev.jdtech.mpv.setLogcatLevel
import dev.jdtech.mpv.stringPropertyFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * mpv engine — the third engine in the chain (ExoPlayer → VLC → mpv),
 * implemented on the midasvo AAR `io.github.midasvo:libmpv:1.4.0`
 * (mpv 0.42.0, FFmpeg 9.1, libplacebo; min API 26), approved by the owner
 * 2026-12-01. Replaces the stub that shipped in the first greenfield pass.
 *
 * Skills applied:
 * - `libmpv-android` — the whole file follows it: options before `init()`
 *   in the README order (`gpu-context=android`, `hwdec=mediacodec`,
 *   `vo=gpu`, `force-window=yes` after the surface attaches),
 *   `volume-max=200` before the `volume` property (200% boost),
 *   `attachSurface` / `detachSurface` on surface changes, `END_FILE`
 *   ERROR → ladder, logcat level WARN in release so stream URLs never
 *   reach logcat (§11), no pixel watchdog (§10 — `time-pos` + cache
 *   state instead).
 * - `multi-engine-coordination` §6 — lazy init (the mpv core is created
 *   only when mpv is actually chosen, never at app start), one active
 *   engine at a time, the Surface is detached before any other engine
 *   attaches to it, no shared FFmpeg state with VLC (the AAR keeps its
 *   own `.so` names: `libmpv.so` + FFmpeg libs, separate from libVLC's),
 *   state lives at the Controller, unified [PlaybackError] mapping.
 * - `three-layer-recovery` — errors are classified at the engine
 *   boundary before the machine sees them; HTTP 884 is invisible from
 *   libmpv (the app's HTTP client owns 884 detection, as for VLC), so
 *   this engine never emits [PlaybackError.ProviderRefusal884] and never
 *   retries anything itself — the [StabilityCoordinator] decides.
 * - `kotlin-concurrency-and-flow` — the engine owns its scope (an
 *   explicit lifecycle: created in [prepare], dead after [release]);
 *   no GlobalScope; state is a [StateFlow] exposed read-only.
 *
 * API VERIFIED (2026-12-01, not from memory): the 1.4.0 AAR was
 * downloaded from Maven Central and every MPVLib member used here was
 * confirmed with `javap` on its `classes.jar` — `create`, `init`,
 * `destroy`, `attachSurface`, `detachSurface`, `command`,
 * `commandWithResult`, `setOptionString`, `setPropertyBoolean`,
 * `setPropertyDouble`, `getPropertyDouble`, `eventFlow()`,
 * `booleanPropertyFlow` / `doublePropertyFlow` / `stringPropertyFlow`,
 * `setLogcatLevel`, `MpvPlayerEvent.EndFile(reason, error)`,
 * `MpvLogLevel.MPV_LOG_LEVEL_WARN`,
 * `MpvEndFileReason.MPV_END_FILE_REASON_*`.
 *
 * PLAYING PROOF (preview correctness): `EngineState.Playing` is emitted
 * only once `time-pos` is strictly advancing while not paused — the same
 * proof VLC uses (Playing event + advancing `TimeChanged`). The
 * Controller therefore keeps showing Buffering until video is really
 * rendering, so the preview never stays black on "Chargement..." after
 * a fallback.
 *
 * THREADING: `prepare()` returns immediately; creation, `init()` and
 * `loadfile` run on the engine scope (background) because `loadfile`
 * can block on the network. `attachSurface` / `detachSurface` are
 * thread-safe libmpv calls and run on the calling thread. `destroy()`
 * runs on the teardown scope (it can block while the core thread exits)
 * and is never called from an event/property callback. `release()` is
 * called on Main by the Controller (contract).
 *
 * PRIVACY: no user data (URLs, MACs, subscriptions) ever appears in a
 * log line, an error message, or a report. mpv error reports carry only
 * the engine id (`MPV`), the mpv error code and the end-file reason.
 * Logcat is capped at WARN: mpv's verbose/info lines include the URLs
 * it opens.
 *
 * GPL (decision 45): libmpv / mpv / FFmpeg are GPL, libVLC is LGPL.
 * The licence texts are bundled in the app (`res/raw/gpl_3_0.txt`,
 * `gpl_2_0.txt`, `lgpl_2_1.txt`) with the component list and the
 * source offer in `res/raw/licences_notice.txt`. A screen to display
 * them inside the app is a decision for the owner (no such screen
 * exists in the interactive prototype).
 *
 * VERIFY AT USE (not claims — check on a real device / at CI):
 * - HTTPS playback (mpv 0.42 sends http(s) through libcurl by default
 *   and the build ships no CA bundle of its own; if a stream fails
 *   with a TLS error, the midasvo-documented fallback is
 *   `curl-enabled=no`, which brings back FFmpeg's own networking).
 * - `hwdec-current` (observed, stored in [hwdecCurrent]): mediacodec
 *   is expected on hardware-decodable streams; software fallback is
 *   mpv's own behaviour when mediacodec cannot initialise.
 * - Buffer-profile translation (`cache-secs` / demuxer options) is not
 *   wired: the Controller passes no buffer profile to any engine, so
 *   mpv runs on its defaults, like ExoPlayer/VLC here.
 * - The 200% volume boost on the mpv path is unproven on-device until
 *   a real device measures it (same verify-at-use as the other engines).
 */
class MpvEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.MPV

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    // The engine owns its scope: an explicit lifecycle (created in
    // prepare, dead after release). No GlobalScope, no leaked jobs.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Teardown scope: finite one-shot native destroy() calls only. It is
    // deliberately NOT cancelled in release(): the engine scope is
    // cancelled there, and a destroy() launched on it would be cancelled
    // before the native core is freed (leaked native core).
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards [mpv] against attach/detach/release racing the setup. */
    private val lock = Any()
    private var mpv: MPVLib? = null
    private var pendingSurface: Surface? = null
    private var currentItem: PlaybackItem? = null
    private var released: Boolean = false
    /** A prepare() that supersedes the one in flight (L1 retry). */
    private var setupGeneration: Int = 0
    private var playingEmitted: Boolean = false
    private var pendingSeekMs: Long = 0L
    private var lastPositionMs: Long = 0L
    private var prevTimePosSec: Double = -1.0
    private var durationMs: Long = 0L
    private var volumePercent: Int = 100
    /** Which decoder mpv actually uses (diagnostics only, never shown). */
    private var hwdecCurrent: String? = null
    private var eventJob: Job? = null
    private var propertyJobs: List<Job> = emptyList()

    override fun attachSurface(surface: Surface?) {
        pendingSurface = surface
        val m = synchronized(lock) { mpv } ?: return
        if (released) return
        runCatching {
            if (surface != null) m.attachSurface(surface) else m.detachSurface()
        }
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) {
        check(!released) { "MpvEngine used after release()" }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // min API 26: the AAR's native libraries cannot load below it.
            // Clean failure — the ladder moves on (Exo → VLC), never a crash.
            _state.value = EngineState.Error(
                PlaybackError.EngineUnavailable(MPV_API26_REASON),
            )
            return
        }
        destroyCurrentMpv() // clean slate: never two mpv cores alive (L1 retry)
        setupGeneration++
        val generation = setupGeneration
        currentItem = item
        playingEmitted = false
        pendingSeekMs = if (item.isLive) 0L else startPositionMs.coerceAtLeast(0L)
        lastPositionMs = 0L
        prevTimePosSec = -1.0
        durationMs = 0L
        hwdecCurrent = null
        _state.value = EngineState.Preparing
        scope.launch { setupAndPlay(item, generation) }
    }

    override fun play() {
        val m = synchronized(lock) { mpv } ?: return
        if (released) return
        runCatching { m.setPropertyBoolean("pause", false) }
        if (_state.value is EngineState.Paused) {
            // Honest transient state: the time-pos flow confirms Playing
            // only once the position is advancing again.
            _state.value = EngineState.Buffering
        }
    }

    override fun pause() {
        val m = synchronized(lock) { mpv } ?: return
        if (released) return
        runCatching { m.setPropertyBoolean("pause", true) }
        val s = _state.value
        if (s is EngineState.Playing || s is EngineState.Buffering) {
            _state.value = EngineState.Paused
        }
    }

    override fun seekTo(positionMs: Long) {
        if (currentItem?.isLive == true) return // live-only: no DVR window
        val m = synchronized(lock) { mpv } ?: return
        if (released) return
        runCatching {
            m.command(
                arrayOf(
                    "seek",
                    (positionMs.coerceAtLeast(0L) / 1000.0).toString(),
                    "absolute",
                ),
            )
        }
    }

    override fun setVolumeGain(percent: Int) {
        volumePercent = percent.coerceIn(0, 200)
        val m = synchronized(lock) { mpv } ?: return
        if (released) return
        // volume-max=200 was set as an option before init(), so 100–200
        // is the internal gain stage, not a clamp.
        runCatching { m.setPropertyDouble("volume", volumePercent.toDouble()) }
    }

    override fun positionMs(): Long = lastPositionMs

    override fun durationMs(): Long = durationMs

    override fun release() {
        if (released) return
        released = true
        destroyCurrentMpv()
        scope.cancel()
        _state.value = EngineState.Released
    }

    // ---- setup ----

    /** True only for the attempt that owns the current [prepare] call. */
    private fun isCurrent(generation: Int): Boolean =
        generation == setupGeneration && !released

    private fun failIfCurrent(generation: Int, error: PlaybackError) {
        if (isCurrent(generation)) {
            _state.value = EngineState.Error(error)
        }
    }

    /** Set one option, logging (never failing) when mpv refuses it. */
    private fun setOption(m: MPVLib, name: String, value: String) {
        val rc = runCatching { m.setOptionString(name, value) }.getOrElse { -1 }
        if (rc != 0) {
            // Option names/values only — never a URL.
            Log.w(TAG, "mpv option $name failed: $rc")
        }
    }

    private suspend fun setupAndPlay(item: PlaybackItem, generation: Int) {
        val m: MPVLib
        try {
            val created = MPVLib.create(appContext)
            if (created == null) {
                failIfCurrent(generation, PlaybackError.EngineUnavailable("mpv-create-null"))
                return
            }
            m = created
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Native load failure (UnsatisfiedLinkError is an Error, not
            // an Exception) or a call racing destroy: the engine is
            // unavailable on this device/build.
            failIfCurrent(generation, PlaybackError.EngineUnavailable("mpv-create-failed"))
            return
        }
        synchronized(lock) {
            if (!isCurrent(generation)) {
                teardownScope.launch { runCatching { m.destroy() } }
                return
            }
            mpv = m
        }
        try {
            // WARN only: mpv's verbose/info lines include the URLs it
            // opens, and no user data may ever reach logcat.
            m.setLogcatLevel(MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN)
            // Options BEFORE init(), README order (libmpv-android §3).
            setOption(m, "gpu-context", "android")
            setOption(m, "hwdec", "mediacodec")
            setOption(m, "volume-max", "200")
            setOption(m, "ao", "audiotrack")
            // Family rule 12-b: every HTTP request carries the VLC UA.
            setOption(m, "user-agent", VLC_USER_AGENT)
            setOption(m, "network-timeout", "15")
            m.init()
        } catch (e: CancellationException) {
            destroyMpv(m)
            throw e
        } catch (e: Throwable) {
            destroyMpv(m)
            failIfCurrent(generation, PlaybackError.EngineUnavailable("mpv-init-failed"))
            return
        }
        if (!isCurrent(generation)) {
            destroyMpv(m)
            return
        }
        // Volume the Controller asked for before prepare().
        runCatching { m.setPropertyDouble("volume", volumePercent.toDouble()) }
        // Surface first, then the post-init options, then load (README order).
        pendingSurface?.let { surface ->
            runCatching { m.attachSurface(surface) }
        }
        setOption(m, "force-window", "yes")
        setOption(m, "vo", "gpu")
        startCollectors(m)
        if (!isCurrent(generation)) {
            // Released or superseded while setting up: never load into a
            // dead engine (a loadfile issued here could blip audio).
            destroyMpv(m)
            return
        }
        // loadfile can block on the network: this coroutine is already on
        // the engine scope (background), never on Main. The Controller's
        // prepare/first-frame timeout (15 s VOD / 10 s live) bounds it.
        val rc = runCatching {
            m.commandWithResult(arrayOf("loadfile", item.url))
        }.getOrElse { -1 }
        if (rc != 0) {
            failIfCurrent(generation, PlaybackError.Unknown("mpv-loadfile-$rc"))
            return
        }
        // State advances via the event/property collectors from here.
    }

    // ---- events & properties ----

    private fun startCollectors(m: MPVLib) {
        eventJob?.cancel()
        propertyJobs.forEach { it.cancel() }
        eventJob = scope.launch {
            m.eventFlow().collect { event ->
                if (released) return@collect
                when (event) {
                    is MpvPlayerEvent.StartFile -> {
                        if (_state.value !is EngineState.Playing) {
                            _state.value = EngineState.Buffering
                        }
                    }
                    is MpvPlayerEvent.FileLoaded -> {
                        if (_state.value !is EngineState.Playing) {
                            _state.value = EngineState.Buffering
                        }
                        applyPendingSeek(m)
                    }
                    is MpvPlayerEvent.PlaybackRestart -> {
                        if (_state.value is EngineState.Preparing) {
                            _state.value = EngineState.Buffering
                        }
                    }
                    is MpvPlayerEvent.EndFile -> onEndFile(event)
                    is MpvPlayerEvent.Dropped -> refreshStateFromProperties(m)
                    is MpvPlayerEvent.QueueOverflow -> refreshStateFromProperties(m)
                    else -> Unit
                }
            }
        }
        propertyJobs = listOf(
            scope.launch {
                m.doublePropertyFlow("time-pos").collect { v ->
                    if (released) return@collect
                    if (v.isNaN() || v < 0.0) return@collect
                    val advancing = prevTimePosSec >= 0.0 && v > prevTimePosSec
                    prevTimePosSec = v
                    lastPositionMs = (v * 1000.0).toLong()
                    if (advancing && !playingEmitted) {
                        val s = _state.value
                        if (s is EngineState.Buffering || s is EngineState.Preparing) {
                            // Playing + position advancing = video rendering.
                            playingEmitted = true
                            _state.value = EngineState.Playing
                        }
                    }
                }
            },
            scope.launch {
                m.doublePropertyFlow("duration").collect { v ->
                    if (released) return@collect
                    durationMs = if (v.isNaN() || v <= 0.0) 0L else (v * 1000.0).toLong()
                }
            },
            scope.launch {
                m.booleanPropertyFlow("pause").collect { paused ->
                    if (released) return@collect
                    if (paused) {
                        if (_state.value is EngineState.Playing) {
                            _state.value = EngineState.Paused
                        }
                    } else {
                        if (_state.value is EngineState.Paused) {
                            _state.value = EngineState.Buffering
                        }
                    }
                }
            },
            scope.launch {
                m.booleanPropertyFlow("vo-configured").collect { configured ->
                    if (released) return@collect
                    if (!configured && _state.value is EngineState.Playing) {
                        // Surface/video output lost: not rendering any more.
                        _state.value = EngineState.Buffering
                    }
                }
            },
            scope.launch {
                m.booleanPropertyFlow("eof-reached").collect { eof ->
                    if (released || !eof) return@collect
                    val s = _state.value
                    if (s is EngineState.Playing ||
                        s is EngineState.Buffering ||
                        s is EngineState.Preparing
                    ) {
                        // Backup for the EndFile event, in case it was dropped.
                        _state.value = if (currentItem?.isLive == true) {
                            EngineState.Error(PlaybackError.SourceDead("mpv-eof-live"))
                        } else {
                            EngineState.Ended
                        }
                    }
                }
            },
            scope.launch {
                m.stringPropertyFlow("hwdec-current").collect { v ->
                    if (released) return@collect
                    hwdecCurrent = v
                }
            },
        )
    }

    private fun onEndFile(event: MpvPlayerEvent.EndFile) {
        when (event.reason) {
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> {
                _state.value = if (currentItem?.isLive == true) {
                    // For live, end-of-media is a source failure, not "finished".
                    EngineState.Error(PlaybackError.SourceDead("mpv-eof-live"))
                } else {
                    EngineState.Ended
                }
            }
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> {
                // mpv attaches no HTTP status: 884 is invisible here (the
                // app's HTTP client owns 884 detection, as for VLC), and
                // the code is generic — Unknown lets the ladder switch
                // once (Auto) or fail with «Lecture impossible» (pinned).
                // Only the mpv error code is kept: never a URL.
                _state.value = EngineState.Error(
                    PlaybackError.Unknown("mpv-endfile-error-${event.error}"),
                )
            }
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP -> {
                // We never issue `stop`; an unexpected stop ends playback.
                _state.value = if (currentItem?.isLive == true) {
                    EngineState.Error(PlaybackError.SourceDead("mpv-stop-live"))
                } else {
                    EngineState.Ended
                }
            }
            // QUIT: the core is quitting (teardown only).
            // REDIRECT: mpv follows the redirect; playback continues on
            // the new entry, so there is nothing to report.
            else -> Unit
        }
    }

    private fun applyPendingSeek(m: MPVLib) {
        val seek = pendingSeekMs
        if (seek <= 0L) return
        pendingSeekMs = 0L
        runCatching {
            m.command(
                arrayOf("seek", (seek / 1000.0).toString(), "absolute"),
            )
        }
    }

    /** Re-read the properties we display after dropped/overflowed events. */
    private fun refreshStateFromProperties(m: MPVLib) {
        runCatching {
            val pos = m.getPropertyDouble("time-pos")
            if (pos != null && !pos.isNaN() && pos >= 0.0) {
                lastPositionMs = (pos * 1000.0).toLong()
            }
            val dur = m.getPropertyDouble("duration")
            if (dur != null && !dur.isNaN() && dur > 0.0) {
                durationMs = (dur * 1000.0).toLong()
            }
        }
    }

    // ---- teardown ----

    /** Detach + destroy one instance. Safe from any thread; destroy is async. */
    private fun destroyMpv(m: MPVLib) {
        synchronized(lock) {
            if (mpv === m) mpv = null
        }
        runCatching { m.detachSurface() }
        teardownScope.launch { runCatching { m.destroy() } }
    }

    /** Cancel the collectors and free the current instance, if any. */
    private fun destroyCurrentMpv() {
        eventJob?.cancel()
        eventJob = null
        propertyJobs.forEach { it.cancel() }
        propertyJobs = emptyList()
        val m = synchronized(lock) { mpv.also { mpv = null } }
        if (m == null) return
        runCatching { m.detachSurface() }
        teardownScope.launch { runCatching { m.destroy() } }
    }

    companion object {
        private const val TAG: String = "MpvEngine"

        /** True: the stub is gone; mpv is a real engine in this build. */
        const val IS_IMPLEMENTED: Boolean = true

        /** mpv needs Android 8.0 (API 26) or newer — the AAR's minimum. */
        const val MIN_API: Int = Build.VERSION_CODES.O

        const val MPV_API26_REASON: String =
            "mpv indisponible: Android 8.0 (API 26) ou supérieur requis"
    }
}
