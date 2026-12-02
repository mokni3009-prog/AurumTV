package com.aurumtv.app.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.Surface
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpEngineDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import android.net.http.HttpEngine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.min
import kotlin.random.Random
import com.aurumtv.app.report.ErrorReporter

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
 * - `media3-datasources-networking` — preferred stack order: HttpEngine
 *   (API 34+) first, `DefaultHttpDataSource` as fallback; User-Agent,
 *   timeouts and redirects centralised here; URLs are never built by UI.
 *   Plan rule 12-b: every HTTP request carries `VLC/<version>
 *   LibVLC/<version>`.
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
 * Threading: built and driven on the Main thread (the Controller's thread).
 * Listener callbacks arrive on Main; they only update state — they never
 * call back into the player from inside an error path that re-enters
 * preparation (the Controller owns recovery).
 */
class ExoEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.EXO

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val gainProcessor = GainAudioProcessor()
    private var player: ExoPlayer? = null
    private var pendingSurface: Surface? = null
    private var currentItem: PlaybackItem? = null
    private var firstFrameRendered: Boolean = false
    private var liveWindowRecoveredOnce: Boolean = false
    private var released: Boolean = false

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> _state.value = EngineState.Buffering
                Player.STATE_READY -> {
                    if (p.isPlaying && firstFrameRendered) {
                        _state.value = EngineState.Playing
                    } else if (p.isPlaying) {
                        _state.value = EngineState.Buffering
                    }
                }
                Player.STATE_ENDED -> _state.value = EngineState.Ended
                Player.STATE_IDLE -> _state.value = EngineState.Preparing
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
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
            firstFrameRendered = true
            val p = player ?: return
            if (p.playbackState == Player.STATE_READY && p.isPlaying) {
                _state.value = EngineState.Playing
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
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

        override fun onPlayerError(error: PlaybackException) {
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
            _state.value = EngineState.Error(classify(error))
        }
    }

    override fun attachSurface(surface: Surface?) {
        pendingSurface = surface
        player?.setVideoSurface(surface)
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) {
        check(!released) { "ExoEngine used after release()" }
        currentItem = item
        firstFrameRendered = false
        liveWindowRecoveredOnce = false
        _state.value = EngineState.Preparing
        val exo = player ?: buildPlayer().also { player = it }
        exo.setVideoSurface(pendingSurface)
        exo.setMediaItem(buildMediaItem(item))
        exo.prepare()
        if (!item.isLive && startPositionMs > 0) {
            exo.seekTo(startPositionMs)
        }
        exo.playWhenReady = true
        exo.play()
    }

    override fun play() {
        player?.play()
    }

    override fun pause() {
        player?.pause()
    }

    override fun seekTo(positionMs: Long) {
        // Live-only streams have no DVR window: seeking is a no-op there
        // (media3-live-only-streaming). The Controller never calls this
        // for live items; guard anyway.
        if (currentItem?.isLive == true) return
        player?.seekTo(positionMs.coerceAtLeast(0))
    }

    override fun setVolumeGain(percent: Int) {
        val p = percent.coerceIn(0, 200)
        // Split range (android-volume-boost §2): 0–100% is player volume,
        // 100–200% is the internal gain stage. Never player.volume > 1.0f.
        player?.volume = min(p, 100) / 100f
        gainProcessor.gain = maxOf(p, 100) / 100f
    }

    override fun positionMs(): Long = player?.currentPosition ?: 0L

    override fun durationMs(): Long {
        val d = player?.duration ?: C.TIME_UNSET
        return if (d == C.TIME_UNSET) 0L else d
    }

    override fun release() {
        if (released) return
        released = true
        player?.removeListener(listener)
        player?.release()
        player = null
        _state.value = EngineState.Released
    }

    // ---- construction (exactly one build path — skill §3 H1) ----

    private fun buildPlayer(): ExoPlayer {
        val renderersFactory = AurumRenderersFactory(appContext, gainProcessor)
        renderersFactory.setEnableDecoderFallback(true)
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(dataSourceFactory())
                    .setLoadErrorHandlingPolicy(AurumLoadErrorHandlingPolicy()),
            )
            .build()
            .also { exo ->
                exo.addListener(listener)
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
            }
    }

    private fun dataSourceFactory(): DataSource.Factory {
        val httpFactory: HttpDataSource.Factory = httpEngineFactory()
            ?: DefaultHttpDataSource.Factory()
                .setUserAgent(VLC_USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(HTTP_TIMEOUT_MS)
                .setReadTimeoutMs(HTTP_TIMEOUT_MS)
        // DefaultDataSource handles file/content URIs; HTTP goes to the
        // factory above. One factory, one User-Agent, one timeout policy.
        return DefaultDataSource.Factory(appContext, httpFactory)
    }

    /**
     * Preferred stack first (media3-datasources-networking): HttpEngine on
     * API 34+. Returns null when unavailable so the caller falls back to
     * DefaultHttpDataSource.
     */
    private fun httpEngineFactory(): HttpDataSource.Factory? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return try {
            val engine = HttpEngine.Builder(appContext).build()
            HttpEngineDataSource.Factory(engine, httpEngineExecutor)
                .setUserAgent(VLC_USER_AGENT)
                .setConnectionTimeoutMs(HTTP_TIMEOUT_MS)
                .setReadTimeoutMs(HTTP_TIMEOUT_MS)
        } catch (throwable: Exception) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "http-engine-fallback", throwable,
                mapOf("engine" to "EXO"),
            )
            null
        }
    }

    private fun buildMediaItem(item: PlaybackItem): MediaItem {
        val uri = Uri.parse(item.url)
        val builder = MediaItem.Builder().setUri(uri)
        // MIME from content, not from the extension alone: playlists serve
        // HLS under extension-less URLs (get.php?...).
        val lower = item.url.lowercase()
        when {
            lower.contains("m3u8") ->
                builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            lower.contains(".mpd") -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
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
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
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
        private const val HTTP_TIMEOUT_MS = 8_000
        internal const val HTTP_PROVIDER_REFUSAL_884 = 884
        /** Single background thread for HttpEngine callbacks (Factory needs an Executor). */
        private val httpEngineExecutor: Executor = Executors.newSingleThreadExecutor()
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
private class AurumLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val httpCode = httpCodeOf(loadErrorInfo.exception)
        if (httpCode == ExoEngine.HTTP_PROVIDER_REFUSAL_884) return C.TIME_UNSET
        if (httpCode == 429) return C.TIME_UNSET // L1 must not hammer a rate limit
        if (httpCode != null && httpCode in 400..499) return C.TIME_UNSET
        if (loadErrorInfo.errorCount > MAX_L1_ATTEMPTS) return C.TIME_UNSET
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
            .build()
    }
}
