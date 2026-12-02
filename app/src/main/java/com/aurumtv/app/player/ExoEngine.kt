package com.aurumtv.app.player

import android.content.Context
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.io.File
import java.security.MessageDigest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.SubtitleView
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.audio.AudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.min
import kotlin.random.Random
import com.aurumtv.app.data.DnsModule
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.report.LiveStabilityProbe
import com.aurumtv.app.report.ImageQualityMonitor
import com.aurumtv.app.settings.SettingsStore

/**
 * Media3 ExoPlayer wrapper — the primary engine.
 *
 * Skills applied:
 * - `android-volume-boost` §2.1/§5 Route A + §3 H1/H2 — [GainAudioProcessor]
 *   installed through a custom [DefaultRenderersFactory] on EVERY player
 *   build path (there is exactly one build path, [buildPlayer]), and audio
 *   offload forced disabled so PCM always flows through the gain stage.
 *   Player volume is never set above 1.0f (BeyondPod rule).
 * - `three-layer-recovery` §3 — [AurumLoadErrorHandlingPolicy]: L1 buffer/
 *   load retry with full-jitter exponential backoff (1s/2s/4s, cap 8s,
 *   3 attempts); `C.TIME_UNSET` (no retry) on HTTP 884, on permanent 4xx,
 *   and once the budget is spent, so the machine escalates to layer 2.
 * - `media3-datasources-networking` — HTTP goes through OkHttp
 *   ([OkHttpDataSource]) on the app client from [DnsModule], so playback
 *   resolves through the user's chosen DoH provider; the client's
 *   interceptor stamps the User-Agent and the client owns timeouts and
 *   redirects. URLs are never built by UI. Plan rule 12-b: every HTTP
 *   request carries `VLC/<version> LibVLC/<version>`.
 * - `media3-hls-dash-adaptive-streaming` — MIME type set explicitly when
 *   the URI extension is unreliable (`.m3u8` → `APPLICATION_M3U8`).
 * - `media3-live-only-streaming` — behind-live-window is recovered by
 *   seeking to the live edge once; a second occurrence escalates.
 * - `media3-video-playback` — SurfaceView (the host's Surface) is the
 *   video output; readiness is `onRenderedFirstFrame` + READY + playing,
 *   never just "prepared".
 * - `media3-audio-playback` — AudioAttributes set (USAGE_MEDIA /
 *   CONTENT_TYPE_MOVIE) and becoming-noisy handled. Audio focus is NOT
 *   requested here: the host (Activity/service) owns it, so the lightweight
 *   preview PlayerController can never steal focus from the main player.
 * - `media3-lifecycle-state` — the player is acquired lazily on first
 *   `prepare` and released exactly once in [release]; no call after it.
 *
 * Threading: ExoPlayer is confined to its application (Main) thread.
 * Every public entry point enforces that confinement itself: mutations
 * are posted to Main when called elsewhere, and synchronous getters
 * return the last Main-thread snapshot instead of touching the player
 * off-thread (field crash 2026-12-02: watchdog sampled currentPosition
 * from Dispatchers.Default). Listener callbacks arrive on Main.
 */
class ExoEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.EXO

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val gainProcessor = GainAudioProcessor()
    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    @Volatile private var gainPercent: Int = 100
    @Volatile private var subtitlesSelected: Boolean = false
    private var pendingSurface: Surface? = null
    private var subtitleView: SubtitleView? = null
    private var currentItem: PlaybackItem? = null
    private var firstFrameRendered: Boolean = false
    private var liveWindowRecoveredOnce: Boolean = false
    private var cleanEofRecoveredOnce: Boolean = false
    private var currentMimeKind: PlaybackMimeKind = PlaybackMimeKind.UNKNOWN
    private var initialMimeKindValue: PlaybackMimeKind = PlaybackMimeKind.UNKNOWN
    private var reinterpretedOnce: Boolean = false
    private var prepareStartedAtMs: Long = 0L
    private var rebufferCount: Int = 0
    private var droppedFrames: Int = 0
    private var lastVideoCodec: String = "unknown"
    private var lastVideoWidth: Int = 0
    private var lastVideoHeight: Int = 0
    private var lastFrameRate: Float = -1f
    private var decoderFallbackStep: Int = 0
    @Volatile private var lastLoadErrorClass: String = "none"
    @Volatile private var lastLoadErrorHttpCode: Int = -1
    @Volatile private var lastLoadErrorCount: Int = 0
    @Volatile private var lastPlayerErrorCode: Int = -1
    private var bandwidthMeter: DefaultBandwidthMeter? = null
    private var liveResyncArmed: Boolean = false
    @Volatile
    private var released: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Local QoE measurement (techniques 132-138/142): startup,
     * rebuffer and dropped-frame counts stay on device and are only
     * attached as generic counts to an actual failure report. No
     * CMCD/RUM egress and no content identity (privacy rule).
     */
    private val analyticsListener = object : AnalyticsListener {
        override fun onPlaybackStateChanged(
            eventTime: AnalyticsListener.EventTime,
            state: Int,
        ) {
            if (state == Player.STATE_BUFFERING && firstFrameRendered) {
                rebufferCount++
                liveResyncArmed = true
            }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            this@ExoEngine.droppedFrames += droppedFrames
            LiveStabilityProbe.markVerified(appContext, 150, "EXO")
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            lastVideoCodec = format.sampleMimeType ?: format.codecs ?: "unknown"
            lastVideoWidth = format.width
            lastVideoHeight = format.height
            lastFrameRate = format.frameRate
            if (format.width > 0 && format.height > 0) {
                LiveStabilityProbe.markVerified(appContext, 151, "EXO")
            }
            ImageQualityMonitor.onVideoFormat(
                appContext, "EXO", format.width, format.height,
                format.frameRate, format.colorInfo?.colorTransfer ?: -1,
            )
        }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ) {
            // Technique 200: count underruns locally; the watchdog /
            // coordinator decide recovery, this listener never acts.
            rebufferCount++
        }
    }

    // Last values read on the application thread. Synchronous getters
    // called off Main return these snapshots; they never touch ExoPlayer.
    @Volatile private var cachedPositionMs: Long = 0L
    @Volatile private var cachedDurationMs: Long = 0L
    @Volatile private var cachedAudioSessionId: Int = 0
    @Volatile private var cachedAudioTracks: List<EngineTrack> = emptyList()
    @Volatile private var cachedSubtitleTracks: List<EngineTrack> = emptyList()
    @Volatile private var cachedSnapshotAtMs: Long = 0L
    @Volatile private var generation: Long = 0L

    private fun isMainThread(): Boolean =
        Looper.myLooper() == Looper.getMainLooper()

    /**
     * Run [block] on ExoPlayer's application thread, preserving call
     * order. A block posted before a new prepare/release is stale and
     * must not act on the next item/player generation.
     */
    private fun runOnMain(block: () -> Unit) {
        if (isMainThread()) {
            block()
        } else {
            val postedGeneration = generation
            mainHandler.post {
                if (!released && postedGeneration == generation) block()
            }
        }
    }

    /** Refresh synchronous-getter snapshots. Main thread only. */
    private fun refreshSnapshots() {
        val exo = player ?: return
        cachedPositionMs = exo.currentPosition
        val duration = exo.duration
        cachedDurationMs = if (duration == C.TIME_UNSET) 0L else duration
        cachedAudioSessionId = exo.audioSessionId
        cachedSnapshotAtMs = android.os.SystemClock.elapsedRealtime()
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            refreshSnapshots()
            val p = player ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    _state.value = EngineState.Buffering
                    maybeResyncLiveEdge(p)
                }
                Player.STATE_READY -> {
                    if (p.isPlaying && firstFrameRendered) {
                        liveResyncArmed = false
                        _state.value = EngineState.Playing
                    } else if (p.isPlaying) {
                        _state.value = EngineState.Buffering
                    }
                }
                Player.STATE_ENDED -> {
                    if (currentItem?.isLive == true && !cleanEofRecoveredOnce) {
                        // Technique 42: clean EOF on live is a reset to
                        // the live edge once, not a finished VOD.
                        cleanEofRecoveredOnce = true
                        ErrorReporter.reportTechnical(
                            appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                            "player", "clean-eof-live-recovery",
                            mapOf("engine" to "EXO", "live" to "true"),
                        )
                        p.seekToDefaultPosition()
                        p.prepare()
                        p.play()
                        _state.value = EngineState.Buffering
                    } else if (currentItem?.isLive == true) {
                        _state.value = EngineState.Error(
                            PlaybackError.SourceDead("clean-eof-live"),
                        )
                    } else {
                        _state.value = EngineState.Ended
                    }
                }
                Player.STATE_IDLE -> _state.value = EngineState.Preparing
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            refreshSnapshots()
            val p = player ?: return
            if (!isPlaying) {
                if (_state.value is EngineState.Playing) {
                    _state.value = EngineState.Paused
                }
                return
            }
            if (p.playbackState == Player.STATE_READY && firstFrameRendered) {
                _state.value = EngineState.Playing
            }
        }

        override fun onRenderedFirstFrame() {
            refreshSnapshots()
            firstFrameRendered = true
            val p = player ?: return
            if (p.playbackState == Player.STATE_READY && p.isPlaying) {
                _state.value = EngineState.Playing
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            refreshSnapshots()
            cachedAudioTracks = tracksOfType(C.TRACK_TYPE_AUDIO)
            cachedSubtitleTracks = tracksOfType(C.TRACK_TYPE_TEXT)
            val p = player ?: return
            if (p.playbackState != Player.STATE_READY) return
            val videoGroups = tracks.groups.count { it.type == C.TRACK_TYPE_VIDEO }
            val audioGroups = tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO }
            val selectedVideo = tracks.groups.any {
                it.type == C.TRACK_TYPE_VIDEO && it.isSelected
            }
            val selectedAudio = tracks.groups.any {
                it.type == C.TRACK_TYPE_AUDIO && it.isSelected
            }
            if ((videoGroups > 0 && !selectedVideo) || (audioGroups > 0 && !selectedAudio)) {
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "track-selection-missing",
                    mapOf(
                        "engine" to "EXO",
                        "videoGroups" to videoGroups.toString(),
                        "audioGroups" to audioGroups.toString(),
                        "selectedVideo" to selectedVideo.toString(),
                        "selectedAudio" to selectedAudio.toString(),
                        "live" to (currentItem?.isLive == true).toString(),
                    ),
                )
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            // Subtitle rendering: ExoPlayer decodes text tracks to cues;
            // the host's SubtitleView draws them. Cue text is display
            // only — never logged or reported.
            subtitleView?.setCues(cueGroup.cues)
        }

        override fun onPlayerError(error: PlaybackException) {
            lastPlayerErrorCode = error.errorCode
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
                !liveWindowRecoveredOnce
            ) {
                liveWindowRecoveredOnce = true
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "behind-live-window-recovery",
                    mapOf("engine" to "EXO", "live" to "true"),
                )
                player?.seekToDefaultPosition()
                return
            }
            // Reinterpretation before decoder fallback: a container
            // misroute must flip once, not burn rendition re-prepares.
            val item = currentItem
            val reinterpreted = if (item != null && !reinterpretedOnce) {
                reinterpretedMimeKind(
                    item.url, item.isLive, currentMimeKind, error.errorCode,
                )
            } else {
                null
            }
            if (item != null && reinterpreted != null) {
                reinterpretedOnce = true
                currentMimeKind = reinterpreted
                MimeVerdictMemory.remember(
                    StabilityCoordinator.sourceKey(item.url), reinterpreted,
                )
                firstFrameRendered = false
                // Successful reinterpretation is recovery, not a defect report.
                player?.setMediaItem(buildMediaItem(item, reinterpreted))
                player?.prepare()
                player?.play()
                _state.value = EngineState.Buffering
                return
            }
            val decoderError = error.errorCode ==
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
            val cap = if (decoderError && currentItem != null) {
                StabilityDecisionPolicy.decoderFallbackCap(
                    currentMimeKind, lastVideoWidth, lastVideoHeight,
                    decoderFallbackStep,
                )
            } else {
                null
            }
            if (cap != null) {
                // No initial quality cap. Only after a proven decoder
                // failure on an adaptive stream with known size above
                // the cap, retry at the next lower rendition ceiling.
                // Progressive/unknown-format failures switch engine
                // promptly instead of re-opening the source.
                decoderFallbackStep++
                val (capW, capH) = cap
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_STABILITY_STATUS,
                    "player", "decoder-rendition-fallback",
                    mapOf(
                        "engine" to "EXO",
                        "errorCode" to error.errorCode.toString(),
                        "codec" to lastVideoCodec,
                        "width" to lastVideoWidth.toString(),
                        "height" to lastVideoHeight.toString(),
                        "capWidth" to capW.toString(),
                        "capHeight" to capH.toString(),
                        "live" to (currentItem?.isLive == true).toString(),
                    ),
                    attachScreenshot = false,
                )
                player?.trackSelectionParameters =
                    player!!.trackSelectionParameters.buildUpon()
                        .setForceHighestSupportedBitrate(false)
                        .setMaxVideoSize(capW, capH)
                        .build()
                firstFrameRendered = false
                player?.prepare()
                player?.play()
                _state.value = EngineState.Buffering
                return
            }
            _state.value = EngineState.Error(classify(error))
        }
    }

    /** Measured stats snapshot (#148-151), forced-on collection. */
    fun statsSnapshot(): StabilityMissingPolicy.StatsSnapshot {
        val exo = player
        val buffered = if (exo != null && isMainThread()) {
            (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        } else -1L
        val bitrate = bandwidthMeter?.bitrateEstimate ?: -1L
        if (bitrate > 0) LiveStabilityProbe.markVerified(appContext, 148, "EXO")
        if (buffered >= 0) LiveStabilityProbe.markVerified(appContext, 149, "EXO")
        return StabilityMissingPolicy.StatsSnapshot(
            downloadBitsPerSecond = bitrate,
            bufferedMs = buffered,
            droppedFrames = droppedFrames,
            width = lastVideoWidth,
            height = lastVideoHeight,
            frameRate = lastFrameRate,
            engine = "EXO",
            capturedAtMs = System.currentTimeMillis(),
        )
    }

    /**
     * #188/#189: after a rebuffer, snap back to the live edge when
     * the measured live offset has drifted far past target. PDT/NTP
     * drift policy is pure-tested; Media3 live offset is the
     * observable signal here.
     */
    private fun maybeResyncLiveEdge(exo: ExoPlayer) {
        if (!liveResyncArmed || currentItem?.isLive != true) return
        val targetMs = SettingsStore(appContext).liveLatencySeconds * 1_000L
        val offsetMs = exo.currentLiveOffset
        if (offsetMs == C.TIME_UNSET) return
        if (StabilityMissingPolicy.shouldResyncLiveEdge(
                rebuffered = true, driftMs = offsetMs, targetOffsetMs = targetMs,
            )
        ) {
            liveResyncArmed = false
            LiveStabilityProbe.markVerified(appContext, 189, "EXO")
            exo.seekToDefaultPosition()
        }
    }

    override fun attachSurface(surface: Surface?) {
        runOnMain {
            if (released) return@runOnMain
            val validSurface = surface?.takeIf { it.isValid }
            if (surface != null && validSurface == null) {
                ErrorReporter.reportTechnical(
                    appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "player", "exo-surface-invalid",
                    mapOf("engine" to "EXO"),
                )
            }
            if (pendingSurface !== validSurface) {
                // A recreated surface has rendered nothing yet, even if
                // the previous surface had. Audio alone is not Playing.
                firstFrameRendered = false
                if (_state.value is EngineState.Playing) {
                    _state.value = EngineState.Buffering
                }
            }
            pendingSurface = validSurface
            player?.setVideoSurface(validSurface)
        }
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) {
        check(!released) { "ExoEngine used after release()" }
        if (!isMainThread()) {
            mainHandler.post { if (!released) prepare(item, startPositionMs) }
            return
        }
        generation++
        currentItem = item
        cachedPositionMs = if (item.isLive) 0L else startPositionMs.coerceAtLeast(0)
        cachedDurationMs = 0L
        cachedAudioTracks = emptyList()
        cachedSubtitleTracks = emptyList()
        firstFrameRendered = false
        liveWindowRecoveredOnce = false
        cleanEofRecoveredOnce = false
        reinterpretedOnce = false
        currentMimeKind = initialMimeKind(
            item.url, item.isLive,
            MimeVerdictMemory.recall(StabilityCoordinator.sourceKey(item.url)),
        )
        initialMimeKindValue = currentMimeKind
        prepareStartedAtMs = android.os.SystemClock.elapsedRealtime()
        rebufferCount = 0
        droppedFrames = 0
        lastVideoCodec = "unknown"
        lastVideoWidth = 0
        lastVideoHeight = 0
        decoderFallbackStep = 0
        lastLoadErrorClass = "none"
        lastLoadErrorHttpCode = -1
        lastLoadErrorCount = 0
        lastPlayerErrorCode = -1
        _state.value = EngineState.Preparing
        val exo = player ?: buildPlayer().also { player = it }
        maxQualityTrackSelectionParameters(exo)
        if (pendingSurface?.isValid != true) {
            pendingSurface = null
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "exo-surface-missing",
                mapOf("engine" to "EXO", "live" to item.isLive.toString()),
            )
        }
        exo.setVideoSurface(pendingSurface)
        exo.setMediaItem(buildMediaItem(item, currentMimeKind))
        exo.prepare()
        if (!item.isLive && startPositionMs > 0) {
            exo.seekTo(startPositionMs)
        }
        exo.playWhenReady = true
        exo.play()
        refreshSnapshots()
    }

    override fun play() {
        runOnMain { if (!released) player?.play() }
    }

    override fun pause() {
        runOnMain {
            if (!released) {
                refreshSnapshots()
                player?.pause()
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        // Live-only streams have no DVR window: seeking is a no-op there
        // (media3-live-only-streaming). The Controller never calls this
        // for live items; guard anyway.
        runOnMain {
            if (released || currentItem?.isLive == true) return@runOnMain
            player?.seekTo(positionMs.coerceAtLeast(0))
            cachedPositionMs = positionMs.coerceAtLeast(0)
        }
    }

    override fun setVolumeGain(percent: Int) {
        val p = percent.coerceIn(0, 200)
        // Split range (android-volume-boost §2): 0–100% is player volume,
        // 100–200% is the internal gain stage. Never player.volume > 1.0f.
        gainPercent = p
        gainProcessor.gain = maxOf(p, 100) / 100f
        runOnMain {
            if (!released) {
                player?.volume = min(p, 100) / 100f
                applyTunnellingPolicy()
            }
        }
    }

    override fun positionMs(): Long {
        if (!isMainThread()) return cachedPositionMs
        refreshSnapshots()
        return cachedPositionMs
    }

    override fun durationMs(): Long {
        if (!isMainThread()) return cachedDurationMs
        refreshSnapshots()
        return cachedDurationMs
    }

    /**
     * Attach (or detach, with `null`) the host's subtitle overlay. Only
     * the ExoPlayer path needs it: VLC renders subtitles natively into
     * the video surface. Detaching clears any cues still on screen.
     */
    fun setSubtitleView(view: SubtitleView?) {
        runOnMain {
            if (subtitleView !== view) subtitleView?.setCues(emptyList())
            subtitleView = view
        }
    }

    override fun audioTracks(): List<EngineTrack> {
        if (!isMainThread()) return cachedAudioTracks
        return tracksOfType(C.TRACK_TYPE_AUDIO).also { cachedAudioTracks = it }
    }

    override fun subtitleTracks(): List<EngineTrack> {
        if (!isMainThread()) return cachedSubtitleTracks
        return tracksOfType(C.TRACK_TYPE_TEXT).also { cachedSubtitleTracks = it }
    }

    override fun selectAudioTrack(id: String) {
        if (!isMainThread()) {
            mainHandler.post { if (!released) selectAudioTrack(id) }
            return
        }
        val exo = player ?: return
        val (group, trackIndex) = resolveTrack(id, C.TRACK_TYPE_AUDIO) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
    }

    override fun selectSubtitleTrack(id: String?) {
        if (!isMainThread()) {
            mainHandler.post { if (!released) selectSubtitleTrack(id) }
            return
        }
        val exo = player ?: return
        subtitlesSelected = id != null
        if (id == null) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
            subtitleView?.setCues(emptyList())
            applyTunnellingPolicy()
            return
        }
        val (group, trackIndex) = resolveTrack(id, C.TRACK_TYPE_TEXT) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
        applyTunnellingPolicy()
    }

    override fun audioSessionId(): Int {
        if (!isMainThread()) return cachedAudioSessionId
        refreshSnapshots()
        return cachedAudioSessionId
    }

    /**
     * Enumerate the current item's tracks of [type]. The id encodes the
     * group index within `currentTracks.groups` plus the track index
     * inside the group, so [resolveTrack] can find the same track again.
     * Labels are display-only (never logged/reported).
     */
    private fun tracksOfType(type: Int): List<EngineTrack> {
        val exo = player ?: return emptyList()
        val result = mutableListOf<EngineTrack>()
        exo.currentTracks.groups.forEachIndexed { groupIndex, group ->
            if (group.type != type) return@forEachIndexed
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val language = format.language?.takeIf { it.isNotBlank() }
                val label = format.label?.takeIf { it.isNotBlank() }
                    ?: language?.uppercase()
                    ?: if (type == C.TRACK_TYPE_AUDIO) {
                        "Audio ${result.size + 1}"
                    } else {
                        "Subtitle ${result.size + 1}"
                    }
                result += EngineTrack(
                    id = "$groupIndex:$trackIndex",
                    label = label,
                    language = language,
                    selected = group.isTrackSelected(trackIndex),
                )
            }
        }
        return result
    }

    /** Resolve an id from [tracksOfType] back to its group + track index. */
    private fun resolveTrack(id: String, type: Int): Pair<Tracks.Group, Int>? {
        val exo = player ?: return null
        val parts = id.split(":")
        if (parts.size != 2) return null
        val groupIndex = parts[0].toIntOrNull() ?: return null
        val trackIndex = parts[1].toIntOrNull() ?: return null
        val group = exo.currentTracks.groups.getOrNull(groupIndex) ?: return null
        if (group.type != type || trackIndex !in 0 until group.length) return null
        return group to trackIndex
    }

    override fun prepareDiagnostic(): Map<String, String> {
        val exo = player
        val onMain = isMainThread()
        return mapOf(
            "engineState" to _state.value.javaClass.simpleName,
            "playbackState" to if (onMain) (exo?.playbackState?.toString() ?: "none") else "off-main",
            "isPlaying" to if (onMain) (exo?.isPlaying?.toString() ?: "false") else "unknown",
            "firstFrameRendered" to firstFrameRendered.toString(),
            "bufferedMs" to if (onMain && exo != null) {
                (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L).toString()
            } else "-1",
            "positionMs" to cachedPositionMs.toString(),
            "mimeKind" to currentMimeKind.name,
            "initialMimeKind" to initialMimeKindValue.name,
            "reinterpreted" to reinterpretedOnce.toString(),
            "decoderFallbackStep" to decoderFallbackStep.toString(),
            "lastLoadErrorClass" to lastLoadErrorClass,
            "lastLoadErrorHttpCode" to lastLoadErrorHttpCode.toString(),
            "lastLoadErrorCount" to lastLoadErrorCount.toString(),
            "lastPlayerErrorCode" to lastPlayerErrorCode.toString(),
            "videoCodec" to lastVideoCodec,
            "width" to lastVideoWidth.toString(),
            "height" to lastVideoHeight.toString(),
            "audioTrackCount" to cachedAudioTracks.size.toString(),
            "audioPlaying" to (onMain && exo?.isPlaying == true &&
                cachedAudioTracks.isNotEmpty()).toString(),
        )
    }

    override fun release() {
        if (released) return
        released = true
        generation++
        if (!isMainThread()) {
            mainHandler.post { releaseOnMain() }
            return
        }
        releaseOnMain()
    }

    private fun releaseOnMain() {
        // No stale cues left on screen when the ladder moves to VLC
        // (which renders its own subtitles natively).
        subtitleView?.setCues(emptyList())
        subtitleView = null
        player?.removeListener(listener)
        player?.release()
        player = null
        trackSelector = null
        cachedAudioSessionId = 0
        cachedAudioTracks = emptyList()
        cachedSubtitleTracks = emptyList()
        _state.value = EngineState.Released
    }

    // ---- construction (exactly one build path — skill §3 H1) ----

    private fun buildPlayer(): ExoPlayer {
        val settings = SettingsStore(appContext)
        val renderersFactory = AurumRenderersFactory(appContext, gainProcessor)
        // hw_decode setting: HW first with SW fallback when on.
        // Hardware first when enabled, but decoder fallback is ALWAYS on:
        // a 4K/HEVC hardware-init failure must fall back instead of
        // dying (owner: both players play all qualities/codecs).
        renderersFactory.setEnableDecoderFallback(true)
        // buffer_size setting -> LoadControl durations (techniques 9/11).
        val (minBuffer, maxBuffer) = when (settings.bufferProfile) {
            "low" -> 5_000 to 15_000
            "high" -> 30_000 to 90_000
            "max" -> 60_000 to 180_000
            else -> 15_000 to 50_000
        }
        // Techniques 10/124/127: network class + memory class bound
        // the user profile; metered/low-memory devices get a smaller
        // ceiling, unmetered Ethernet/Wi-Fi keeps the chosen profile.
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity?.activeNetwork
            ?.let { connectivity.getNetworkCapabilities(it) }
        val metered = capabilities?.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
        ) != true
        val activityManager =
            appContext.getSystemService(ActivityManager::class.java)
        val lowMemory = activityManager?.isLowRamDevice == true ||
            (activityManager?.memoryClass ?: 256) <= 128
        val boundedMaxBuffer = when {
            lowMemory -> min(maxBuffer, 30_000)
            metered -> min(maxBuffer, 50_000)
            else -> maxBuffer
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                min(minBuffer, boundedMaxBuffer), boundedMaxBuffer, 1_000, 2_000,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .apply {
                if (settings.timeshiftEnabled) {
                    // 30-minute back-buffer ceiling; disk cache below
                    // carries the 500 MB internal cap (decision 43).
                    setBackBuffer(30 * 60_000, true)
                }
            }
            .build()
        val bandwidthMeter = DefaultBandwidthMeter.Builder(appContext)
            .setResetOnNetworkTypeChange(true)
            .build()
            .also { this.bandwidthMeter = it }
        val selector = DefaultTrackSelector(
            appContext,
            AdaptiveTrackSelection.Factory(),
        )
        trackSelector = selector
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setTrackSelector(selector)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(
                AurumMediaSourceFactory(
                    dataSourceFactory(), { currentMimeKind },
                ) { errorClass, httpCode, count ->
                    lastLoadErrorClass = errorClass
                    lastLoadErrorHttpCode = httpCode ?: -1
                    lastLoadErrorCount = count
                },
            )
            .build()
            .also { exo ->
                exo.addListener(listener)
                exo.addAnalyticsListener(analyticsListener)
                exo.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    /* handleAudioFocus = */ false,
                )
                exo.setHandleAudioBecomingNoisy(true)
                // Audio offload must stay disabled so PCM always flows
                // through the gain stage (skill §3 H2).
                exo.trackSelectionParameters = exo.trackSelectionParameters
                    .buildUpon()
                    .setAudioOffloadPreferences(
                        AudioOffloadPreferences.Builder()
                            .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                            .build(),
                    )
                    .build()
                applyTunnellingPolicy()
            }
    }

    private fun isTelevision(): Boolean {
        val uiMode = appContext.getSystemService(UiModeManager::class.java)
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    /**
     * Decision 27: tunnelling on TV only, and never when it could
     * bypass gain >100% or selected subtitles.
     */
    private fun applyTunnellingPolicy() {
        val selector = trackSelector ?: return
        val enabled = StabilityDecisionPolicy.tunnellingAllowed(
            isTelevision = isTelevision(),
            gainPercent = gainPercent,
            subtitlesSelected = subtitlesSelected,
        )
        selector.setParameters(
            selector.parameters.buildUpon()
                .setTunnelingEnabled(enabled)
                .build(),
        )
    }

    /**
     * Highest-rendition policy: no video/audio caps and the highest
     * supported bitrate forced, so adaptive streams always pick their
     * best rendition (max-quality promise). The ONLY exception is the
     * user's explicit `lower_quality_after_cuts` setting (default OFF):
     * when enabled, forcing is lifted and ABR may step down after cuts.
     * Applied on every prepare via buildUpon, so audio-offload prefs and
     * any track overrides already set are preserved.
     */
    private fun maxQualityTrackSelectionParameters(exo: ExoPlayer) {
        val lowerQualityAfterCuts = SettingsStore(appContext).lowerQualityAfterCuts
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .apply {
                if (lowerQualityAfterCuts) {
                    setForceHighestSupportedBitrate(false)
                } else {
                    setMaxVideoBitrate(Int.MAX_VALUE)
                    setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    setMaxAudioBitrate(Int.MAX_VALUE)
                    setForceHighestSupportedBitrate(true)
                }
            }
            .build()
        applyTunnellingPolicy()
    }

    private fun dataSourceFactory(): DataSource.Factory {
        // HTTP(S) through OkHttp on the DoH app client: the chosen DNS
        // provider (Settings #23) resolves playback hosts, the client
        // interceptor stamps the VLC User-Agent, and timeouts/redirects
        // come from the client. DefaultDataSource still handles
        // file/content URIs around it.
        val httpFactory: HttpDataSource.Factory = OkHttpDataSource.Factory(
            DnsModule.playbackClient(appContext, DnsModule.selectedProvider(appContext)),
        )
        val upstream = DefaultDataSource.Factory(appContext, httpFactory)
        if (!SettingsStore(appContext).timeshiftEnabled) return upstream
        // Techniques 16/96/97/102: LRU disk cache for timeshift with
        // hashed keys. The raw URL (which may carry account data) is
        // never used as a cache key or stored in the cache index.
        return CacheDataSource.Factory()
            .setCache(timeshiftCache(appContext))
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory { dataSpec ->
                val raw = dataSpec.key ?: dataSpec.uri.toString()
                MessageDigest.getInstance("SHA-256")
                    .digest(raw.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private fun buildMediaItem(
        item: PlaybackItem,
        mimeKind: PlaybackMimeKind,
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(Uri.parse(item.url))
        if (item.isLive) {
            // live_latency setting -> target live offset (23-25).
            val offsetMs = SettingsStore(appContext).liveLatencySeconds * 1_000L
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(offsetMs)
                    .setMinOffsetMs(offsetMs / 2)
                    .setMaxOffsetMs(offsetMs * 2)
                    .build(),
            )
        }
        // Explicit MIME routes extension-less live URLs (get.php?...)
        // to HlsMediaSource instead of progressive extraction (3003).
        when (mimeKind) {
            PlaybackMimeKind.HLS -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            PlaybackMimeKind.DASH -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
            PlaybackMimeKind.UNKNOWN -> Unit
        }
        return builder.build()
    }

    /** Classify a Media3 error at the engine boundary (three-layer-recovery §2). */
    private fun classify(error: PlaybackException): PlaybackError {
        val httpCode = httpCodeOf(error)
        if (httpCode == HTTP_PROVIDER_REFUSAL_884) return PlaybackError.ProviderRefusal884()
        if (httpCode == 429) return PlaybackError.RateLimit429()
        if (httpCode != null && httpCode in 400..499) {
            return PlaybackError.Permanent4xx(httpCode)
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ->
                PlaybackError.BehindLiveWindow()
            // Container/manifest this engine cannot parse (3001–3004):
            // a format problem, not a network one — switch engines
            // instead of landing in Unknown (field report: 3003).
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                PlaybackError.Decoder(error.errorCode.toString())
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
                PlaybackError.Decoder()
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED ->
                PlaybackError.TransientNetwork()
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                PlaybackError.SourceDead()
            PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
            PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION ->
                PlaybackError.Drm()
            else -> PlaybackError.Unknown(error.errorCode.toString())
        }
    }

    companion object {
        internal const val HTTP_PROVIDER_REFUSAL_884 = 884

        @Volatile
        private var sharedTimeshiftCache: SimpleCache? = null

        @Synchronized
        private fun timeshiftCache(context: Context): SimpleCache =
            sharedTimeshiftCache ?: SimpleCache(
                File(context.cacheDir, "timeshift"),
                LeastRecentlyUsedCacheEvictor(500L * 1024 * 1024),
            ).also { sharedTimeshiftCache = it }
    }
}

/** Walk the cause chain for an HTTP response code (Media3 exposes none on LoadErrorInfo). */
internal fun httpCodeOf(throwable: Throwable?): Int? {
    var current = throwable
    while (current != null) {
        if (current is HttpDataSource.InvalidResponseCodeException) {
            return current.responseCode
        }
        current = current.cause
    }
    return null
}

/**
 * Layer 1 — buffer/load retry inside ExoPlayer (three-layer-recovery §3).
 * Full-jitter exponential backoff: ~1s, ~2s, ~4s, capped at 8s, 3 attempts.
 * Returns [C.TIME_UNSET] ("do not retry") for HTTP 884, permanent 4xx, and
 * once the budget is spent — the machine then escalates to layer 2 instead
 * of looping. L1 is invisible by design: the user sees a brief spinner.
 */
private class AurumLoadErrorHandlingPolicy(
    private val mimeKind: () -> PlaybackMimeKind = { PlaybackMimeKind.HLS },
    private val onLoadError: (String, Int?, Int) -> Unit = { _, _, _ -> },
) : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val httpCode = httpCodeOf(loadErrorInfo.exception)
        // Generic diagnostic only: exception class + HTTP code + count.
        runCatching {
            onLoadError(
                loadErrorInfo.exception.javaClass.simpleName,
                httpCode, loadErrorInfo.errorCount,
            )
        }
        if (httpCode == ExoEngine.HTTP_PROVIDER_REFUSAL_884) return C.TIME_UNSET
        if (StabilityDecisionPolicy.isTerminalLoadError(
                loadErrorInfo.exception.javaClass.simpleName,
                loadErrorInfo.mediaLoadData.dataType,
                mimeKind(),
            )
        ) return C.TIME_UNSET
        if (loadErrorInfo.errorCount > MAX_L1_ATTEMPTS) return C.TIME_UNSET
        if (httpCode == 408 || httpCode == 429) {
            // Technique 36: honour Retry-After when present, bounded;
            // otherwise a conservative fixed delay. Never hammer.
            val retryAfterSec = (loadErrorInfo.exception as?
                HttpDataSource.InvalidResponseCodeException)
                ?.headerFields?.entries
                ?.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.firstOrNull()?.toLongOrNull()
            return ((retryAfterSec ?: 5L).coerceIn(1L, 30L)) * 1_000L
        }
        if (httpCode != null && httpCode in 400..499) return C.TIME_UNSET
        val base = min(1000L shl (loadErrorInfo.errorCount - 1), 8000L)
        return Random.nextLong(0, base + 1)
    }

    companion object {
        private const val MAX_L1_ATTEMPTS = 3
    }
}

/**
 * The single renderers factory for this app: installs the gain stage into
 * the audio sink. There is no second build path (no plain fallback player),
 * so the boost can never silently die the way it did in Zeno Play
 * (android-volume-boost §3 H1).
 */
private class AurumRenderersFactory(
    context: Context,
    private val gainProcessor: GainAudioProcessor,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        return DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf<AudioProcessor>(gainProcessor))
            .setAudioTrackBufferSizeProvider(
                DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(500_000)
                    .setMaxPcmBufferDurationUs(600_000)
                    .setTargetPcmBufferDurationUs(500_000)
                    .build(),
            )
            .build()
    }
}

/**
 * HLS uses chunkless preparation (techniques 46/98); every other
 * container keeps Media3's default factory (DASH/progressive/RAW).
 * Same data source + classified load-error policy on both paths.
 */
private class AurumMediaSourceFactory(
    dataSourceFactory: DataSource.Factory,
    mimeKind: () -> PlaybackMimeKind = { PlaybackMimeKind.HLS },
    onLoadError: (String, Int?, Int) -> Unit = { _, _, _ -> },
) : MediaSource.Factory {
    private val policy = AurumLoadErrorHandlingPolicy(mimeKind, onLoadError)
    // #190-192 app-side DRM support: Widevine sessions through the
    // same DoH data source + classified load policy. License/key
    // rotation and renewal remain server/session dependent; no
    // license URL or key material is ever reported.
    private val drmProvider =
        androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider().apply {
            setDrmHttpDataSourceFactory(dataSourceFactory)
            setDrmLoadErrorHandlingPolicy(policy)
        }
    private val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)
        .setDrmSessionManagerProvider(drmProvider)
        .setLoadErrorHandlingPolicy(policy)
    private val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
        .setDrmSessionManagerProvider(drmProvider)
        .setLoadErrorHandlingPolicy(policy)
        .setAllowChunklessPreparation(true)
        // LL-HLS: blocking reload + delta updates on, partial
        // segments off (owner decisions 3/4/5, 2026-12-02).
        .setPlaylistParserFactory(LlHlsPlaylistParserFactory())

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        if (mediaItem.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8) {
            hlsFactory.createMediaSource(mediaItem)
        } else {
            defaultFactory.createMediaSource(mediaItem)
        }

    override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

    override fun setDrmSessionManagerProvider(
        provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
    ): MediaSource.Factory {
        defaultFactory.setDrmSessionManagerProvider(provider)
        hlsFactory.setDrmSessionManagerProvider(provider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }
}
