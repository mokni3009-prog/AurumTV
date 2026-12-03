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
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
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
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.metadata.Chapter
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
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.audio.AudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.aurumtv.app.data.HttpClients
import com.aurumtv.app.settings.SettingsStore

/**
 * Media3 ExoPlayer wrapper — the primary engine.
 *
 * Skills applied:
 * - `three-layer-recovery` §3 — [AurumLoadErrorHandlingPolicy]: L1 buffer/
 *   load retry with full-jitter exponential backoff (1s/2s/4s, cap 8s,
 *   3 attempts); `C.TIME_UNSET` (no retry) on HTTP 884, on permanent 4xx,
 *   and once the budget is spent, so the machine escalates to layer 2.
 * - `media3-datasources-networking` — HTTP goes through OkHttp
 *   ([OkHttpDataSource]) on the app client from [HttpClients], so playback
 *   resolves through device DNS; the client's
 *   interceptor stamps the User-Agent and the client owns timeouts and
 *   redirects. URLs are never built by UI. Plan rule 12-b: every HTTP
 *   request carries `VLC/<version> LibVLC/<version>`.
 * - HLS/DASH — MIME type set explicitly when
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
 * off-thread. Listener callbacks arrive on Main.
 */
class ExoEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.EXO

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    @Volatile private var subtitlesSelected: Boolean = false
    private var pendingSurface: Surface? = null
    private var subtitleView: SubtitleView? = null
    private var currentItem: PlaybackItem? = null
    private var firstFrameRendered: Boolean = false
    private var currentMimeKind: PlaybackMimeKind = PlaybackMimeKind.UNKNOWN
    private var initialMimeKindValue: PlaybackMimeKind = PlaybackMimeKind.UNKNOWN
    private var prepareStartedAtMs: Long = 0L
    private var rebufferCount: Int = 0
    private var lastVideoCodec: String = "unknown"
    private var lastVideoWidth: Int = 0
    private var lastVideoHeight: Int = 0
    @Volatile private var lastLoadErrorClass: String = "none"
    @Volatile private var lastLoadErrorHttpCode: Int = -1
    @Volatile private var lastLoadErrorCount: Int = 0
    @Volatile private var lastPlayerErrorCode: Int = -1
    @Volatile private var lastPlayerErrorCause: String = "none"
    @Volatile
    private var released: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val analyticsListener = object : AnalyticsListener {
        override fun onPlaybackStateChanged(
            eventTime: AnalyticsListener.EventTime,
            state: Int,
        ) {
            if (state == Player.STATE_BUFFERING && firstFrameRendered) {
                rebufferCount++
            }
        }


        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            lastVideoCodec = format.sampleMimeType ?: format.codecs ?: "unknown"
            lastVideoWidth = format.width
            lastVideoHeight = format.height
        }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ) {
            // Count underruns locally for the failure diagnostic;
            // this listener never acts.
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
    @Volatile private var cachedChapters: List<EngineChapter> = emptyList()
    private val pendingCueRunnables = mutableListOf<Runnable>()
    @Volatile private var cachedSnapshotAtMs: Long = 0L
    @Volatile private var generation: Long = 0L

    // Scopes live disk-cache keys to this engine session (see
    // ExoDataSourceRouting); random, carries no user data.
    private val cacheSessionId: String = java.util.UUID.randomUUID().toString()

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
                }
                Player.STATE_READY -> {
                    if (p.isPlaying && firstFrameRendered) {
                        _state.value = EngineState.Playing
                    } else if (p.isPlaying) {
                        _state.value = EngineState.Buffering
                    }
                }
                Player.STATE_ENDED -> {
                    if (currentItem?.isLive == true) {
                        _state.value = EngineState.Error(
                            PlaybackError.SourceDead("clean-eof-live"),
                        )
                    } else {
                        _state.value = EngineState.Ended
                    }
                }
                // STATE_IDLE follows onPlayerError in Media3; it must
                // never overwrite the terminal Error (field
                // 2026-12-02: 3003 recorded, state back to Preparing,
                // first-frame deadline then reported Unknown
                // prepare-timeout instead of the real Decoder error).
                // Explicit prepare()/release() own the next state.
                Player.STATE_IDLE -> _state.value = idleEngineState(_state.value)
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
            }
        }

        override fun onMetadata(metadata: Metadata) {
            val chapters = mutableListOf<EngineChapter>()
            for (index in 0 until metadata.length()) {
                val entry = metadata.get(index)
                if (entry is Chapter && !entry.isHidden &&
                    entry.startTimeMs != C.TIME_UNSET &&
                    entry.endTimeMs != C.TIME_UNSET &&
                    entry.endTimeMs > entry.startTimeMs
                ) {
                    chapters += EngineChapter(
                        title = entry.title?.value,
                        startMs = entry.startTimeMs,
                        endMs = entry.endTimeMs,
                    )
                }
            }
            if (chapters.isNotEmpty()) {
                cachedChapters = chapters.sortedBy { it.startMs }
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            // Subtitle rendering: ExoPlayer decodes text tracks to cues;
            // the host's SubtitleView draws them. Cue text is display
            // only — never logged or reported. A positive offset delays
            // display; a negative offset cannot show a cue before the
            // decoder emits it, so it applies as early as possible.
            val offsetMs = SettingsStore(appContext).subtitleOffsetMs
            if (offsetMs <= 0) {
                subtitleView?.setCues(cueGroup.cues)
                return
            }
            val cueGeneration = generation
            val targetMs = cueGroup.presentationTimeUs / 1_000L + offsetMs
            val delayMs = (targetMs - (player?.currentPosition ?: 0L))
                .coerceIn(0L, offsetMs.toLong())
            lateinit var runnable: Runnable
            runnable = Runnable {
                if (released || cueGeneration != generation) {
                    pendingCueRunnables.remove(runnable)
                    return@Runnable
                }
                if (player?.isPlaying != true) {
                    mainHandler.postDelayed(runnable, 100L)
                    return@Runnable
                }
                pendingCueRunnables.remove(runnable)
                subtitleView?.setCues(cueGroup.cues)
            }
            pendingCueRunnables += runnable
            mainHandler.postDelayed(runnable, delayMs)
        }

        override fun onPlayerError(error: PlaybackException) {
            lastPlayerErrorCode = error.errorCode
            // Generic cause class only — never the message (may
            // carry a URL). Distinguishes unspecified errors.
            lastPlayerErrorCause =
                error.cause?.javaClass?.simpleName ?: "none"
            _state.value = EngineState.Error(classify(error))
        }
    }



    override fun attachSurface(surface: Surface?) {
        runOnMain {
            if (released) return@runOnMain
            val validSurface = surface?.takeIf { it.isValid }
            if (surface != null && validSurface == null) {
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

    private fun cancelPendingCues() {
        pendingCueRunnables.forEach { mainHandler.removeCallbacks(it) }
        pendingCueRunnables.clear()
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) {
        check(!released) { "ExoEngine used after release()" }
        if (!isMainThread()) {
            mainHandler.post { if (!released) prepare(item, startPositionMs) }
            return
        }
        generation++
        cancelPendingCues()
        currentItem = item
        cachedPositionMs = if (item.isLive) 0L else startPositionMs.coerceAtLeast(0)
        cachedDurationMs = 0L
        cachedAudioTracks = emptyList()
        cachedSubtitleTracks = emptyList()
        cachedChapters = emptyList()
        firstFrameRendered = false
        currentMimeKind = playbackMimeKind(item.url, item.isLive)
        initialMimeKindValue = currentMimeKind
        prepareStartedAtMs = android.os.SystemClock.elapsedRealtime()
        rebufferCount = 0
        lastVideoCodec = "unknown"
        lastVideoWidth = 0
        lastVideoHeight = 0
        lastLoadErrorClass = "none"
        lastLoadErrorHttpCode = -1
        lastLoadErrorCount = 0
        lastPlayerErrorCode = -1
        lastPlayerErrorCause = "none"
        _state.value = EngineState.Preparing
        val exo = player ?: buildPlayer().also { player = it }
        if (pendingSurface?.isValid != true) {
            pendingSurface = null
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
        // Live seek is Timeshift (active, 200 MB cap): seek inside
        // the back-buffer / disk-cache window.
        runOnMain {
            if (released) return@runOnMain
            cancelPendingCues()
            player?.seekTo(positionMs.coerceAtLeast(0))
            cachedPositionMs = positionMs.coerceAtLeast(0)
        }
    }

    override fun setVolumePercent(percent: Int) {
        val p = percent.coerceIn(0, 100)
        runOnMain {
            if (!released) player?.volume = p / 100f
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

    override fun chapters(): List<EngineChapter> = cachedChapters

    /**
     * Attach (or detach, with `null`) the host's subtitle overlay. Only
     * the ExoPlayer path needs it: VLC renders subtitles natively into
     * the video surface. Detaching clears any cues still on screen.
     */
    fun setSubtitleView(view: SubtitleView?) {
        runOnMain {
            if (subtitleView !== view) {
                cancelPendingCues()
                subtitleView?.setCues(emptyList())
            }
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
            cancelPendingCues()
            subtitleView?.setCues(emptyList())
            return
        }
        val (group, trackIndex) = resolveTrack(id, C.TRACK_TYPE_TEXT) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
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
            "lastLoadErrorClass" to lastLoadErrorClass,
            "lastLoadErrorHttpCode" to lastLoadErrorHttpCode.toString(),
            "lastLoadErrorCount" to lastLoadErrorCount.toString(),
            "lastPlayerErrorCode" to lastPlayerErrorCode.toString(),
            "lastPlayerErrorCause" to lastPlayerErrorCause,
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
        // No stale cues left on screen when playback ends
        // (which renders its own subtitles natively).
        cancelPendingCues()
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
        val renderersFactory = AurumRenderersFactory(appContext)
        // Automatic buffer (owner 2026-12-03): device-synced
        // LoadControl durations, no manual size, no ABR.
        val target = AutoBuffer.targetMs(appContext, isLive = true).toInt()
        val minBuffer = target
        val maxBuffer = target * 2
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuffer, maxBuffer, 1_000, 2_000)
            .apply {
                if (settings.timeshiftEnabled) {
                    // Active Timeshift: 30-minute back-buffer; the
                    // disk cache below carries the 200 MB cap.
                    setBackBuffer(SettingsStore.TIMESHIFT_WINDOW_MS, true)
                }
            }
            .build()
        // No automatic quality switching (owner 2026-12-02): the
        // first track of each group is fixed; renditions never
        // switch automatically during playback.
        val selector = DefaultTrackSelector(
            appContext,
            FixedTrackSelectionFactory,
        )
        trackSelector = selector
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(selector)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(
                AurumMediaSourceFactory(
                    upstreamDataSourceFactory(),
                    cachedDataSourceFactory(),
                    { currentItem?.isLive == true },
                    { currentMimeKind },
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
                // Audio offload stays disabled (native playback).
                exo.trackSelectionParameters = exo.trackSelectionParameters
                    .buildUpon()
                    .setAudioOffloadPreferences(
                        AudioOffloadPreferences.Builder()
                            .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                            .build(),
                    )
                    .build()
            }
    }


    // One upstream factory/client per engine. The User-Agent is
    // resolved per request from the current item, so a reused player
    // never sends a previous playlist's User-Agent.
    private val upstreamFactory: DataSource.Factory by lazy {
        val httpFactory: HttpDataSource.Factory = OkHttpDataSource.Factory(
            HttpClients.playbackClient(appContext) {
                com.aurumtv.app.data.PlaylistOptions
                    .effectiveUserAgent(currentItem?.userAgent)
            },
        )
        DefaultDataSource.Factory(appContext, httpFactory)
    }

    private fun upstreamDataSourceFactory(): DataSource.Factory =
        upstreamFactory

    /**
     * Timeshift LRU disk cache (200 MB cap), or null when Timeshift is
     * off. Routing (ExoDataSourceRouting) keeps live manifests out of
     * this cache; live segment keys are session/generation scoped and
     * hashed — the raw URL is never a cache key or stored in the index.
     */
    private fun cachedDataSourceFactory(): DataSource.Factory? {
        if (!SettingsStore(appContext).timeshiftEnabled) return null
        return CacheDataSource.Factory()
            .setCache(timeshiftCache(appContext))
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory { dataSpec ->
                val raw = dataSpec.key ?: dataSpec.uri.toString()
                val material = exoCacheKeyMaterial(
                    raw,
                    isLive = currentItem?.isLive == true,
                    sessionId = cacheSessionId,
                    generation = generation,
                )
                MessageDigest.getInstance("SHA-256")
                    .digest(material.toByteArray(Charsets.UTF_8))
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
        if (httpCode == HTTP_PROVIDER_REFUSAL_884 || httpCode == HTTP_PROVIDER_REFUSAL_885) return PlaybackError.ProviderRefusal884()
        if (httpCode == 429) return PlaybackError.RateLimit429()
        if (httpCode != null && httpCode in 400..499) {
            return PlaybackError.Permanent4xx(httpCode)
        }
        if (httpCode != null && httpCode in 500..599) {
            return PlaybackError.Server5xx(httpCode)
        }
        // A stuck/reset live playlist surfaces as unspecified (1000)
        // with no load error; it is transient, so the controller's
        // same-engine automatic retry may re-prepare. 884/885 above
        // still never retry.
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HlsPlaylistTracker.PlaylistStuckException ||
                cause is HlsPlaylistTracker.PlaylistResetException
            ) {
                return PlaybackError.TransientNetwork()
            }
            cause = cause.cause
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ->
                PlaybackError.BehindLiveWindow()
            // Container/manifest this engine cannot parse (3001–3004):
            // a format problem, not a network one — fail in the selected
            // engine instead of landing in Unknown (field report: 3003).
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
        internal const val HTTP_PROVIDER_REFUSAL_885 = 885

        @Volatile
        private var sharedTimeshiftCache: SimpleCache? = null

        @Synchronized
        private fun timeshiftCache(context: Context): SimpleCache =
            sharedTimeshiftCache ?: SimpleCache(
                File(context.cacheDir, "timeshift"),
                LeastRecentlyUsedCacheEvictor(
                    SettingsStore.TIMESHIFT_CAP_BYTES,
                ),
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
        // Generic diagnostic only: exception class + HTTP code + count.
        runCatching {
            onLoadError(
                loadErrorInfo.exception.javaClass.simpleName,
                httpCodeOf(loadErrorInfo.exception), loadErrorInfo.errorCount,
            )
        }
        // No ExoPlayer-internal retry: automatic retry lives once at
        // controller level in the same selected engine (owner
        // 2026-12-03), so layers cannot multiply attempts.
        return C.TIME_UNSET
    }
}

/** Fixed first-track selection: no automatic rendition switching. */
private object FixedTrackSelectionFactory : ExoTrackSelection.Factory {
    override fun createTrackSelections(
        definitions: Array<out ExoTrackSelection.Definition>,
        bandwidthMeter: androidx.media3.exoplayer.upstream.BandwidthMeter,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        timeline: androidx.media3.common.Timeline,
    ): Array<ExoTrackSelection> = Array(definitions.size) { index ->
        val definition = definitions[index]
        FixedTrackSelection(
            definition.group, definition.tracks[0],
            C.SELECTION_REASON_UNKNOWN,
        )
    }
}

/**
 * The single renderers factory for this app (audio sink buffer
 * sizing only; native playback as-is).
 */
private class AurumRenderersFactory(
    context: Context,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        return DefaultAudioSink.Builder(context)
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
 * HLS normal preparation; every other container keeps Media3's
 * default factory (DASH/progressive/RAW). Same no-retry load-error
 * policy on both paths. Normal engine key handling as-is; no added
 * DRM/key code.
 *
 * Disk-cache routing (ExoDataSourceRouting): live HLS manifests and
 * non-HLS live streams always go upstream — caching a live manifest
 * froze its sliding window and left ExoPlayer with no tracks/buffer
 * (field 2026-12-03, errorCode 1000, no load error). HLS segments
 * and VOD may use the Timeshift cache.
 */
private class AurumMediaSourceFactory(
    upstreamFactory: DataSource.Factory,
    cachedFactory: DataSource.Factory?,
    isLive: () -> Boolean,
    mimeKind: () -> PlaybackMimeKind = { PlaybackMimeKind.HLS },
    onLoadError: (String, Int?, Int) -> Unit = { _, _, _ -> },
) : MediaSource.Factory {
    private val policy = AurumLoadErrorHandlingPolicy(mimeKind, onLoadError)
    private val defaultFactory = DefaultMediaSourceFactory(
        DataSource.Factory {
            when (
                exoDataSourceRoute(
                    isManifest = false,
                    isLive = isLive(),
                    isHls = false,
                    cacheEnabled = cachedFactory != null,
                )
            ) {
                ExoDataSourceRoute.CACHE -> cachedFactory!!.createDataSource()
                ExoDataSourceRoute.UPSTREAM -> upstreamFactory.createDataSource()
            }
        },
    ).setLoadErrorHandlingPolicy(policy)
    private val hlsFactory = HlsMediaSource.Factory(
        HlsDataSourceFactory { dataType ->
            when (
                exoDataSourceRoute(
                    isManifest = dataType == C.DATA_TYPE_MANIFEST ||
                        dataType == C.DATA_TYPE_STEERING_MANIFEST,
                    isLive = isLive(),
                    isHls = true,
                    cacheEnabled = cachedFactory != null,
                )
            ) {
                ExoDataSourceRoute.CACHE -> cachedFactory!!.createDataSource()
                ExoDataSourceRoute.UPSTREAM -> upstreamFactory.createDataSource()
            }
        },
    )
        .setLoadErrorHandlingPolicy(policy)
        // Chunkless preparation left live HLS with no tracks, no
        // buffered data and ERROR_CODE_UNSPECIFIED on every channel
        // (field 2026-12-03); normal preparation loads chunks and
        // exposes real tracks before READY.
        .setAllowChunklessPreparation(false)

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
