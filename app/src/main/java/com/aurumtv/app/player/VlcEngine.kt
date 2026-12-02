package com.aurumtv.app.player

import com.aurumtv.app.settings.SettingsStore
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IVLCVout
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.report.ImageQualityMonitor
import com.aurumtv.app.report.LiveStabilityProbe

/**
 * libVLC wrapper — the second engine.
 *
 * Skills applied:
 * - `libvlc-kotlin-wrapper` — the whole file follows it: one [LibVLC] per
 *   process (process-lifetime singleton below, application context only),
 *   `Media` built from a [Uri] never a String (P-01), `attachViews` /
 *   `detachViews` on Main, fixed release order stop → detachViews →
 *   release (P-03), never call libvlc inside `onEvent` (P-02: events go
 *   through a [Channel] and a collector coroutine acts on them), HW
 *   decoder with software fallback (P-09), readiness = Playing event +
 *   advancing `TimeChanged` (§4 — there is no `onRenderedFirstFrame`
 *   equivalent in libVLC).
 * - `multi-engine-coordination` §6 — lazy init (LibVLC is created only
 *   when VLC is actually chosen), no shared native state with the other
 *   engine, the surface is detached before any other engine attaches to it.
 * - `kotlin-concurrency-and-flow` — the engine owns its scope (an explicit
 *   lifecycle: the engine), the event Channel is single-consumer, state is
 *   a `StateFlow` exposed read-only.
 *
 * PREVIEW CORRECTNESS (the deleted scaffold's defect): after an
 * ExoPlayer → VLC fallback the old preview stayed black on "Chargement..."
 * because the state left Buffering on the Playing event while no frame was
 * ever rendered. Here `EngineState.Playing` is emitted only after a
 * `Playing` event, advancing time, a Vout, a non-empty video layout,
 * and a selected video track — never on audio alone. The Controller
 * therefore keeps showing Buffering until video is really on screen.
 *
 * NOTE (verify at build time): the `IVLCVout` method names/signatures are
 * taken from the libvlc-kotlin-wrapper skill, which marks them
 * "verify at use" against the pinned `libvlc-all` 3.7.8 AAR. If the AAR
 * renames them, this file is the one place to adapt.
 */
class VlcEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.VLC

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    // The engine owns its scope: it is an explicit lifecycle (created in
    // prepare, dead after release). No GlobalScope, no leaked jobs.
    private val scope = CoroutineScope(SupervisorJob())
    // Teardown scope: finite one-shot native release() calls only. It is
    // deliberately NOT cancelled in release(): the engine scope is
    // cancelled there, and a release() launched on it would be cancelled
    // before the native player is freed (leaked native player).
    @OptIn(ExperimentalCoroutinesApi::class)
    private val teardownScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1),
    )
    private val eventChannel =
        Channel<Pair<Int, MediaPlayer.Event>>(Channel.UNLIMITED)
    @Volatile private var eventGeneration: Int = 0
    private var eofRecoveries: Int = 0
    private var eventJob: Job? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var pendingSurface: Surface? = null
    private var currentItem: PlaybackItem? = null
    private var released: Boolean = false
    private var playingSignalled: Boolean = false
    @Volatile private var voutCount: Int = 0
    @Volatile private var videoLayoutReady: Boolean = false
    @Volatile private var timeAdvanced: Boolean = false
    private var pendingSeekMs: Long = 0L
    private var lastTimeMs: Long = 0L
    private var durationMs: Long = 0L
    @Volatile private var layoutWidth: Int = -1
    @Volatile private var layoutHeight: Int = -1
    @Volatile private var bufferingPercent: Float = -1f
    @Volatile private var cachingMs: Int = 1_500
    private var lastStatsReadBytes: Int = -1
    private var lastStatsAtMs: Long = 0L
    /** Guards async Main posts against a release/prepare that superseded them. */
    private var attachGeneration: Int = 0
    @Volatile private var intentionalDetach: Boolean = false
    @Volatile private var voutReattachAttempted: Boolean = false

    private val voutCallback = object : IVLCVout.Callback {
        override fun onSurfacesCreated(vout: IVLCVout) {
            // Surface existence alone is not a rendered frame; the Vout
            // event + layout + selected track complete the proof.
        }

        override fun onSurfacesDestroyed(vout: IVLCVout) {
            // The surface died (rotation, background, HDMI switch). The
            // Controller re-attaches a fresh surface via attachSurface().
            videoLayoutReady = false
            voutCount = 0
            if (shouldReportSurfaceDestroyed(
                    released, intentionalDetach,
                    pendingSurface?.isValid == true,
                    _state.value is EngineState.Playing,
                )
            ) {
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "vlc-surface-destroyed",
                    mapOf(
                        "engine" to "VLC",
                        "live" to (currentItem?.isLive == true).toString(),
                    ),
                )
                _state.value = EngineState.Buffering
            }
        }
    }

    override fun attachSurface(surface: Surface?) {
        val validSurface = surface?.takeIf { it.isValid }
        if (surface != null && validSurface == null) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "vlc-surface-invalid",
                mapOf("engine" to "VLC"),
            )
        }
        intentionalDetach = validSurface == null
        if (pendingSurface !== validSurface) {
            videoLayoutReady = false
            voutCount = 0
            if (validSurface != null && _state.value is EngineState.Playing) {
                _state.value = EngineState.Buffering
            }
        }
        pendingSurface = validSurface
        val mp = player ?: return
        attachGeneration++
        val attachGen = attachGeneration
        runOnMain {
            if (attachGen != attachGeneration || released) return@runOnMain
            attachVout(mp)
        }
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) =
        prepareInternal(item, startPositionMs, resetEofRecoveries = true)

    private fun prepareInternal(
        item: PlaybackItem,
        startPositionMs: Long,
        resetEofRecoveries: Boolean,
    ) {
        check(!released) { "VlcEngine used after release()" }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (!released) {
                    prepareInternal(item, startPositionMs, resetEofRecoveries)
                }
            }
            return
        }
        if (resetEofRecoveries) eofRecoveries = 0
        // Stale events from a previous attempt must never verdict
        // this one: bump generation and drain the queue.
        eventGeneration++
        while (eventChannel.tryReceive().isSuccess) { /* drain */ }
        currentItem = item
        intentionalDetach = pendingSurface?.isValid != true
        if (pendingSurface?.isValid != true) {
            pendingSurface = null
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "vlc-surface-missing",
                mapOf("engine" to "VLC", "live" to item.isLive.toString()),
            )
        }
        playingSignalled = false
        voutCount = 0
        videoLayoutReady = false
        voutReattachAttempted = false
        timeAdvanced = false
        pendingSeekMs = if (item.isLive) 0L else startPositionMs
        lastTimeMs = 0L
        durationMs = 0L
        layoutWidth = -1
        layoutHeight = -1
        bufferingPercent = -1f
        lastStatsReadBytes = -1
        lastStatsAtMs = 0L
        _state.value = EngineState.Preparing

        val vlc = LibVlcHolder.get(appContext)
        stopPlayer() // clean slate: never two players alive (P-05)
        val mp = MediaPlayer(vlc)
        player = mp
        eventJob?.cancel()
        eventJob = scope.launch { collectEvents() }
        val eventGen = eventGeneration
        mp.setEventListener { event ->
            // P-02: never call libvlc inside onEvent. Forward only,
            // tagged with this attempt's generation.
            eventChannel.trySend(eventGen to event)
        }
        attachGeneration++
        val attachGen = attachGeneration
        runOnMain {
            if (attachGen != attachGeneration || released) return@runOnMain
            attachVout(mp)
        }
        // P-01: Media from a Uri, never from a raw String URL.
        val media = Media(vlc, Uri.parse(item.url))
        // Plan rule 12-b: every HTTP request carries the VLC
        // User-Agent — libVLC's native HTTP stack included, not only
        // the OkHttp paths. Reconnect keeps a live HTTP stream alive
        // across a dropped connection instead of prepare-timeout.
        media.addOption(":http-user-agent=${com.aurumtv.app.VlcUserAgent.value}")
        media.addOption(":http-reconnect=true")
        // Privacy rule: no CMCD/session-correlation header. The
        // CMCD feature is retained as partial pending the owner's
        // intermediary choice; no session identifier is sent direct.
        val vlcSettings = SettingsStore(appContext)
        cachingMs = when (vlcSettings.bufferProfile) {
            "low" -> 500
            "high" -> 3_000
            "max" -> 6_000
            else -> 1_500
        }
        media.addOption(":network-caching=$cachingMs")
        // Highest adaptive rendition; late frames are dropped rather
        // than letting audio/video drift accumulate (techniques 53/211).
        media.addOption(":adaptive-logic=highest")
        media.addOption(":drop-late-frames=true")
        // Max quality: never cap adaptive rendition below source.
        media.addOption(":adaptive-maxwidth=7680")
        media.addOption(":adaptive-maxheight=4320")
        if (item.isLive) {
            media.addOption(
                ":live-caching=${vlcSettings.liveLatencySeconds * 1_000}",
            )
        }
        // HW decode with software fallback (P-09), per hw_decode.
        media.setHWDecoderEnabled(vlcSettings.hwDecode, true)
        if (!vlcSettings.hwDecode) media.addOption(":avcodec-hw=none")
        mp.media = media
        media.release() // the player holds its own reference now
        mp.play()
    }

    override fun play() {
        runOnMain { if (!released) player?.play() }
    }

    override fun pause() {
        runOnMain { if (!released) player?.pause() }
    }

    override fun seekTo(positionMs: Long) {
        runOnMain {
            if (released || currentItem?.isLive == true) return@runOnMain
            player?.setTime(positionMs.coerceAtLeast(0))
        }
    }

    override fun setVolumeGain(percent: Int) {
        // VLC's own volume scale, 0..200 (android-volume-boost §2.3).
        // VERIFY AT USE: if the linked libVLC clamps at 100, the boost
        // above 100% is fake on this path and must be reported, not hidden.
        runOnMain { if (!released) player?.setVolume(percent.coerceIn(0, 200)) }
    }

    override fun positionMs(): Long = lastTimeMs

    override fun durationMs(): Long = durationMs

    /**
     * Measured VLC stats (#148-151). Download rate is estimated from
     * libVLC read-bytes delta; buffered ms from buffering percent of
     * the configured cache; dropped frames = lost pictures;
     * resolution/fps from current video track or layout. Fields the
     * engine does not expose stay -1 — never faked.
     */
    fun statsSnapshot(): StabilityMissingPolicy.StatsSnapshot {
        val mp = player
        val stats = runCatching { mp?.media?.stats }.getOrNull()
        val track = runCatching { mp?.currentVideoTrack }.getOrNull()
        val now = System.currentTimeMillis()
        var downloadBps = -1L
        val readBytes = stats?.readBytes ?: -1
        if (readBytes >= 0 && lastStatsReadBytes >= 0 && now > lastStatsAtMs) {
            val deltaBytes = (readBytes - lastStatsReadBytes).coerceAtLeast(0)
            downloadBps = deltaBytes * 8_000L / (now - lastStatsAtMs)
        }
        if (readBytes >= 0) {
            lastStatsReadBytes = readBytes
            lastStatsAtMs = now
        }
        val bufferedMs = if (bufferingPercent >= 0f) {
            (cachingMs * bufferingPercent / 100f).toLong()
        } else -1L
        val width = track?.width?.takeIf { it > 0 } ?: layoutWidth
        val height = track?.height?.takeIf { it > 0 } ?: layoutHeight
        val fps = if (track != null && track.frameRateDen > 0) {
            track.frameRateNum.toFloat() / track.frameRateDen.toFloat()
        } else -1f
        if (downloadBps > 0) LiveStabilityProbe.markVerified(appContext, 148, "VLC")
        if (bufferedMs >= 0) LiveStabilityProbe.markActive(appContext, 149, "VLC")
        if (stats != null) LiveStabilityProbe.markVerified(appContext, 150, "VLC")
        if (width > 0 && height > 0) {
            LiveStabilityProbe.markVerified(appContext, 151, "VLC")
            ImageQualityMonitor.onVideoFormat(
                appContext, "VLC", width, height, fps, colorTransfer = -1,
            )
        }
        return StabilityMissingPolicy.StatsSnapshot(
            downloadBitsPerSecond = downloadBps,
            bufferedMs = bufferedMs,
            droppedFrames = stats?.lostPictures ?: -1,
            width = width,
            height = height,
            frameRate = fps,
            engine = "VLC",
            capturedAtMs = now,
        )
    }

    override fun audioTracks(): List<EngineTrack> {
        val mp = player ?: return emptyList()
        return runCatching {
            val selectedId = mp.audioTrack
            // libVLC lists a "disable" pseudo-track with id -1; it is not
            // a real audio track and never belongs in the menu.
            mp.audioTracks.orEmpty()
                .filter { it.id != -1 }
                .mapIndexed { index, track ->
                    EngineTrack(
                        id = track.id.toString(),
                        // Display only — never logged or reported.
                        label = track.name?.takeIf { it.isNotBlank() }
                            ?: "Audio ${index + 1}",
                        language = null, // TrackDescription exposes no language
                        selected = track.id == selectedId,
                    )
                }
        }.getOrElse {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "vlc-audio-tracks-unavailable",
                mapOf("engine" to "VLC"),
            )
            emptyList()
        }
    }

    override fun subtitleTracks(): List<EngineTrack> {
        val mp = player ?: return emptyList()
        return runCatching {
            val selectedId = mp.spuTrack
            // id -1 is libVLC's "disable subtitles" entry; the menu adds
            // its own Off row, so only real tracks are listed here.
            // VLC renders the selected spu track natively into the surface.
            mp.spuTracks.orEmpty()
                .filter { it.id != -1 }
                .mapIndexed { index, track ->
                    EngineTrack(
                        id = track.id.toString(),
                        // Display only — never logged or reported.
                        label = track.name?.takeIf { it.isNotBlank() }
                            ?: "Subtitle ${index + 1}",
                        language = null, // TrackDescription exposes no language
                        selected = track.id == selectedId,
                    )
                }
        }.getOrElse {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "vlc-subtitle-tracks-unavailable",
                mapOf("engine" to "VLC"),
            )
            emptyList()
        }
    }

    override fun selectAudioTrack(id: String) {
        val trackId = id.toIntOrNull() ?: return
        runOnMain { if (!released) player?.setAudioTrack(trackId) }
    }

    override fun selectSubtitleTrack(id: String?) {
        // libVLC: spu track -1 = subtitles off.
        runOnMain { if (!released) player?.setSpuTrack(id?.toIntOrNull() ?: -1) }
    }

    /** libVLC exposes no Android audio session id — honest 0, no fake EQ attach. */
    override fun audioSessionId(): Int = 0

    override fun prepareDiagnostic(): Map<String, String> = mapOf(
        "engineState" to _state.value.javaClass.simpleName,
        "playingSignalled" to playingSignalled.toString(),
        "timeAdvanced" to timeAdvanced.toString(),
        "voutCount" to voutCount.toString(),
        "videoLayoutReady" to videoLayoutReady.toString(),
        "bufferingPercent" to bufferingPercent.toInt().toString(),
        "positionMs" to lastTimeMs.toString(),
        "width" to layoutWidth.toString(),
        "height" to layoutHeight.toString(),
        "audioPlaying" to (playingSignalled && timeAdvanced).toString(),
    )

    override fun release() {
        if (released) return
        intentionalDetach = true
        released = true
        attachGeneration++
        eventJob?.cancel()
        eventChannel.close()
        stopPlayer()
        scope.cancel()
        _state.value = EngineState.Released
    }

    // ---- internals ----

    /**
     * Manual surface wiring (skill §5): the Controller hands us a raw
     * Surface, not a VLCVideoLayout, so we go through `vlcVout`.
     * Must run on Main.
     */
    private fun attachVout(mp: MediaPlayer) {
        val surface = pendingSurface
        val vout = mp.vlcVout
        if (surface == null) {
            // Detach is a normal lifecycle transition (preview stop,
            // full-player exit, surface destruction). It is not a
            // missing-surface defect; prepare() reports that case.
            runCatching { vout.detachViews() }
            runCatching { vout.removeCallback(voutCallback) }
            return
        }
        vout.removeCallback(voutCallback) // re-attach must not double-register
        vout.setVideoSurface(surface, null)
        vout.addCallback(voutCallback)
        vout.attachViews { _, width, height, visibleWidth, visibleHeight, _, _ ->
            videoLayoutReady = width > 0 && height > 0 &&
                visibleWidth > 0 && visibleHeight > 0
            if (width > 0 && height > 0) {
                layoutWidth = width
                layoutHeight = height
                LiveStabilityProbe.markVerified(appContext, 151, "VLC")
                ImageQualityMonitor.onVideoFormat(
                    appContext, "VLC", width, height, -1f, colorTransfer = -1,
                )
            }
            maybeEmitPlaying()
        }
    }

    /**
     * Serialized lifecycle: clear listener + detach views on Main
     * (IVLCVout is main-thread), then native stop/release on the
     * single-thread teardown dispatcher — never on Main (nativeStop
     * ANR), never parallel with another teardown, and never awaited.
     */
    private fun stopPlayer() {
        intentionalDetach = true
        val mp = player ?: return
        player = null
        runCatching { mp.setEventListener(null) }
        runOnMain {
            runCatching { mp.vlcVout.detachViews() }
            runCatching { mp.vlcVout.removeCallback(voutCallback) }
        }
        teardownScope.launch {
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }
    }

    /**
     * The only place libvlc state is read as a consequence of an event.
     * Runs in a coroutine, never inside `onEvent` (P-02).
     */
    private suspend fun collectEvents() {
        for ((generation, event) in eventChannel) {
            if (released) return
            if (generation != eventGeneration) continue
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    _state.value = EngineState.Buffering
                }
                MediaPlayer.Event.Buffering -> {
                    bufferingPercent = event.buffering
                    if (_state.value !is EngineState.Playing) {
                        _state.value = EngineState.Buffering
                    }
                    if (event.buffering >= 100f) maybeReattachVout()
                }
                MediaPlayer.Event.Playing -> {
                    playingSignalled = true
                    if (pendingSeekMs > 0) {
                        player?.setTime(pendingSeekMs)
                        pendingSeekMs = 0L
                    }
                    // Do NOT emit Playing yet: audio can advance with
                    // no picture. Video proof is checked centrally.
                    if (_state.value !is EngineState.Playing) {
                        _state.value = EngineState.Buffering
                    }
                    maybeReattachVout()
                    maybeEmitPlaying()
                }
                MediaPlayer.Event.TimeChanged -> {
                    if (event.timeChanged > lastTimeMs) timeAdvanced = true
                    lastTimeMs = event.timeChanged
                    maybeEmitPlaying()
                }
                MediaPlayer.Event.Vout -> {
                    voutCount = event.voutCount
                    if (voutCount <= 0) videoLayoutReady = false
                    maybeEmitPlaying()
                }
                MediaPlayer.Event.LengthChanged -> {
                    durationMs = event.lengthChanged
                }
                MediaPlayer.Event.Paused -> {
                    _state.value = EngineState.Paused
                }
                MediaPlayer.Event.Stopped -> {
                    // Fail fast: stopped before a rendered frame is a
                    // failed attempt (even if Playing was signalled
                    // with no vout), not Idle burning the deadline.
                    _state.value = if (_state.value is EngineState.Playing) {
                        EngineState.Idle
                    } else {
                        EngineState.Error(
                            PlaybackError.EngineCrash("vlc-stopped-before-frame"),
                        )
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    // Live EOF: one in-engine re-prepare recovery
                    // (mirror EXO clean-EOF; transient server close /
                    // segment gap), then SourceDead. VOD ends normally.
                    val item = currentItem
                    when (StabilityDecisionPolicy.vlcLiveEof(
                        item?.isLive == true, eofRecoveries,
                    )) {
                        StabilityDecisionPolicy.VlcLiveEof.RECOVER_ONCE -> {
                            eofRecoveries++
                            ErrorReporter.reportTechnical(
                                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                                "player", "vlc-live-eof-recovery",
                                mapOf("engine" to "VLC", "live" to "true"),
                                attachScreenshot = false,
                            )
                            _state.value = EngineState.Buffering
                            if (item != null) {
                                mainHandler.post {
                                    if (!released) {
                                        prepareInternal(
                                            item, 0L,
                                            resetEofRecoveries = false,
                                        )
                                    }
                                }
                            }
                        }
                        StabilityDecisionPolicy.VlcLiveEof.SOURCE_DEAD ->
                            _state.value = EngineState.Error(
                                PlaybackError.SourceDead("vlc-end-reached-live"),
                            )
                        StabilityDecisionPolicy.VlcLiveEof.ENDED ->
                            _state.value = EngineState.Ended
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    // libVLC attaches no reason code. Classification by
                    // context only: unknown → the ladder switches once.
                    // (HTTP 884 cannot be seen from libvlc events; the
                    // app's HTTP client owns 884 detection.)
                    _state.value = EngineState.Error(PlaybackError.Unknown("vlc-error"))
                }
            }
        }
    }

    /**
     * One bounded vout re-attach per attempt when libVLC signalled
     * Playing (field 2026-12-02: buffering=100%, playingSignalled,
     * voutCount=0, layout not ready, position 0 until prepare
     * timeout) — the surface attach was lost, the source was not
     * dead. Runs on Main (IVLCVout is main-thread), never inside
     * onEvent. If the re-attach does not produce a vout/layout, the
     * Controller deadline still reports the genuine no-frame.
     */
    private fun maybeReattachVout() {
        if (!StabilityDecisionPolicy.shouldReattachVlcVout(
                playingSignalled = playingSignalled,
                voutCount = voutCount,
                videoLayoutReady = videoLayoutReady,
                surfaceValid = pendingSurface?.isValid == true,
                alreadyReattached = voutReattachAttempted,
                released = released,
            )
        ) return
        voutReattachAttempted = true
        val mp = player ?: return
        val attachGen = attachGeneration
        runOnMain {
            if (released || attachGen != attachGeneration || player !== mp) {
                return@runOnMain
            }
            runCatching { mp.vlcVout.detachViews() }
            attachVout(mp)
        }
    }

    /**
     * Emit Playing only with video proof: VLC Playing + advancing time
     * + live Vout + non-empty layout + selected video track. Any
     * missing piece keeps Buffering until the
     * Controller deadline, which reports audio-only/black-frame and
     * falls back instead of claiming success.
     */
    private fun maybeEmitPlaying() {
        if (!playingSignalled || !timeAdvanced || voutCount <= 0 ||
            !videoLayoutReady || pendingSurface?.isValid != true ||
            _state.value is EngineState.Playing
        ) return
        val mp = player ?: return
        val videoReady = runCatching {
            // Layout dimensions above are the rendered-size proof;
            // currentVideoTrack metadata can lag on live HLS.
            mp.videoTrack != -1 && mp.videoTracksCount > 0
        }.getOrDefault(false)
        if (videoReady) {
            _state.value = EngineState.Playing
        }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }
}

/**
 * Genuine surface loss while playing is reported/recovered;
 * intentional detach/release/exit is normal lifecycle and must
 * neither report nor flip state. Pure, unit-tested.
 */
internal fun shouldReportSurfaceDestroyed(
    released: Boolean,
    intentionalDetach: Boolean,
    surfaceStillValid: Boolean,
    playing: Boolean,
): Boolean = !released && !intentionalDetach && surfaceStillValid && playing

/**
 * One LibVLC per process (skill §3 rule 1), application context only
 * (P-06), created lazily on first VLC use — never at app start
 * (multi-engine-coordination §6 rule 5). It is intentionally never
 * released: releasing it while a player lives is a crash source, and
 * the main + preview controllers share it (two MediaPlayers on one
 * LibVLC is supported; each has its own Surface).
 */
private object LibVlcHolder {
    @Volatile
    private var instance: LibVLC? = null

    @Synchronized
    fun get(appContext: Context): LibVLC {
        return instance ?: LibVLC(
            appContext,
            arrayListOf(
                "--network-caching=6000",
                "--file-caching=6000",
                "--live-caching=6000",
                "--avcodec-hw=any",
                "--vout=android-display",
                "--clock-jitter=0",
            ),
        ).also { instance = it }
    }
}
