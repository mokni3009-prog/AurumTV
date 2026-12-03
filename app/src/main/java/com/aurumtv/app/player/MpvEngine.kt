package com.aurumtv.app.player

import android.content.Context
import android.os.Build
import android.view.Surface
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.report.LiveStabilityProbe
import com.aurumtv.app.settings.SettingsStore
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.getPropertyNode
import dev.jdtech.mpv.setLogcatLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToLong

/**
 * libmpv wrapper — the mpv engine (midasvo libmpv 1.4.0,
 * `io.github.midasvo:libmpv:1.4.0`, Kotlin wrapper [MPVLib]).
 *
 * Skills applied:
 * - `libmpv-android` — options before `init()` in the README order
 *   (`gpu-context=android`, `vo=gpu`, `hwdec=mediacodec`), surface
 *   attached only when it exists, `force-window=yes` after attach,
 *   observer callbacks on mpv's event thread kept short (never block,
 *   never `destroy()` from a callback), `destroy()` on a background
 *   thread after detaching the surface, logcat level WARN so stream
 *   URLs never reach logcat.
 * - Same contract discipline as [VlcEngine]: one state flow, settings
 *   read at prepare time, measured stats only (-1 when the engine does
 *   not expose a value, never faked), generic error reporting only.
 *
 * This engine plays only what it is given. It contains no engine
 * switching and no fallback of any kind: a failure is reported as an
 * [EngineState.Error] and the Controller decides what happens next
 * (same-engine retry included). Re-prepare on this same instance is
 * the retry path and is handled cleanly via `loadfile ... replace`
 * on an `idle=yes` core.
 *
 * PLAYING PROOF: [EngineState.Playing] is emitted only after
 * FILE_LOADED, with `time-pos` actually advancing, `vo-configured`
 * true, not paused and not paused-for-cache, on a valid surface —
 * never just because `loadfile` was accepted and never on audio
 * alone. A surface change resets the proof, exactly like VLC's
 * vout/layout proof, so a recreated surface cannot inherit a stale
 * Playing.
 *
 * PARTIAL (HTTP 884): mpv exposes no HTTP status to the client API,
 * so a provider refusal cannot be detected here and is never
 * invented. END_FILE/ERROR is classified generically from context
 * and the mpv error code only (see [classifyEndFileError]).
 *
 * MIN SDK: the libmpv AAR requires API 26 while the app minSdk is 23.
 * On API < 26 [prepare] emits [PlaybackError.EngineUnavailable]
 * instead of touching the native library and crashing.
 *
 * Privacy: no URL, title, host or account data in any log line,
 * error detail or report — engine id, mpv error code / end-file
 * reason, live flag and counts only. No CMCD or session-correlation
 * header is ever set (`http-header-fields` is left unset).
 */
class MpvEngine(context: Context) : IPlayerEngine {

    override val id: EngineId = EngineId.MPV

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    // All blocking libmpv calls are serialised on one background
    // thread: the client API serialises through a single core lock
    // anyway, and a slow network open must never block Main or the
    // mpv-event observer thread.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1),
    )

    // Teardown scope: finite one-shot native destroy() only. It is
    // deliberately NOT cancelled in release(): the engine scope is
    // cancelled there, and a destroy() launched on it would be
    // cancelled before the native core is freed (leaked handle).
    @OptIn(ExperimentalCoroutinesApi::class)
    private val teardownScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1),
    )

    @Volatile private var mpv: MPVLib? = null
    @Volatile private var pendingSurface: Surface? = null
    @Volatile private var currentItem: PlaybackItem? = null
    @Volatile private var released: Boolean = false
    @Volatile private var prepareGeneration: Int = 0

    // Per-attempt playback proof (reset on every prepare/surface change).
    @Volatile private var startFileSeen: Boolean = false
    @Volatile private var fileLoaded: Boolean = false
    @Volatile private var playbackRestarted: Boolean = false
    @Volatile private var timeAdvanced: Boolean = false
    @Volatile private var voConfigured: Boolean = false
    @Volatile private var paused: Boolean = false
    @Volatile private var pausedForCache: Boolean = false
    @Volatile private var intentionalDetach: Boolean = false

    @Volatile private var positionMsCache: Long = 0L
    @Volatile private var durationMsCache: Long = 0L
    @Volatile private var lastTimePosSec: Double = -1.0
    @Volatile private var pendingSeekMs: Long = 0L
    @Volatile private var volumePercent: Int = 100
    @Volatile private var cacheBufferingPercent: Long = -1L
    @Volatile private var videoWidth: Int = -1
    @Volatile private var videoHeight: Int = -1
    @Volatile private var hwdecCurrent: String = ""

    /**
     * Observer callbacks run on mpv's event thread: keep them short,
     * never block, never destroy from here. Anything that calls back
     * into libmpv is posted to [scope].
     */
    private val observer = object : MPVLib.EventObserver {
        override fun event(eventId: Int) {
            if (released) return
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                    startFileSeen = true
                    if (_state.value is EngineState.Preparing) {
                        _state.value = EngineState.Buffering
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    fileLoaded = true
                    if (_state.value !is EngineState.Playing &&
                        _state.value !is EngineState.Paused &&
                        _state.value !is EngineState.Error
                    ) {
                        _state.value = EngineState.Buffering
                    }
                    applyPendingSeekAndVolume()
                    maybeEmitPlaying()
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    playbackRestarted = true
                    maybeEmitPlaying()
                }
                MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                    // Format changed: refresh cached dimensions off
                    // the event thread, then re-check the proof.
                    scope.launch {
                        if (!released) {
                            refreshVideoParams()
                            maybeEmitPlaying()
                        }
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_QUEUE_OVERFLOW -> {
                    // Event consumer fell behind: state may be stale,
                    // re-read the properties the proof depends on.
                    scope.launch { if (!released) refreshProofProperties() }
                }
                MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN -> {
                    if (_state.value !is EngineState.Released) {
                        _state.value = EngineState.Error(
                            PlaybackError.EngineCrash("mpv-shutdown"),
                        )
                    }
                }
                // SEEK / AUDIO_RECONFIG / IDLE / TICK: no state change.
                // A seek does not un-prove rendering; the time-pos
                // baseline is reset by seekTo() itself.
                else -> Unit
            }
        }

        override fun eventEndFile(reason: Int, error: Int) {
            if (released) return
            // An END_FILE arriving before this attempt's START_FILE
            // belongs to the previous item replaced by loadfile; it
            // must never verdict the new attempt.
            if (!startFileSeen) return
            when (reason) {
                MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> {
                    // Live EOF is a dead source (transient server
                    // close / segment gap): report it and let the
                    // Controller retry on this same engine. VOD ends.
                    _state.value = if (currentItem?.isLive == true) {
                        EngineState.Error(
                            PlaybackError.SourceDead("mpv-end-reached-live"),
                        )
                    } else {
                        EngineState.Ended
                    }
                }
                MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> {
                    _state.value = EngineState.Error(classifyEndFileError(error))
                }
                // STOP / QUIT are our own stop/replace/release;
                // REDIRECT is followed internally by mpv. None of
                // them is a playback failure.
                else -> Unit
            }
        }

        override fun eventProperty(property: String, value: Double) {
            if (released) return
            when (property) {
                "time-pos" -> {
                    if (!startFileSeen) return
                    if (fileLoaded && lastTimePosSec >= 0.0 &&
                        value > lastTimePosSec + TIME_ADVANCE_EPSILON_SEC
                    ) {
                        timeAdvanced = true
                    }
                    lastTimePosSec = value
                    positionMsCache = (value * 1_000.0).roundToLong().coerceAtLeast(0L)
                    maybeEmitPlaying()
                }
                "duration" -> {
                    if (startFileSeen) {
                        durationMsCache =
                            (value * 1_000.0).roundToLong().coerceAtLeast(0L)
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (released) return
            when (property) {
                "pause" -> {
                    paused = value
                    if (value) {
                        if (fileLoaded &&
                            _state.value !is EngineState.Error &&
                            _state.value !is EngineState.Ended &&
                            _state.value !is EngineState.Released
                        ) {
                            _state.value = EngineState.Paused
                        }
                    } else if (_state.value is EngineState.Paused) {
                        // Re-prove rendering after unpause: position
                        // must advance again before Playing returns.
                        timeAdvanced = false
                        lastTimePosSec = positionMsCache / 1_000.0
                        _state.value = EngineState.Buffering
                        maybeEmitPlaying()
                    }
                }
                "vo-configured" -> {
                    voConfigured = value
                    if (!value && _state.value is EngineState.Playing &&
                        !intentionalDetach
                    ) {
                        // Video output lost while playing (surface
                        // died): back to Buffering until a surface
                        // re-attaches and rendering is re-proven.
                        timeAdvanced = false
                        _state.value = EngineState.Buffering
                    }
                    maybeEmitPlaying()
                }
                "paused-for-cache" -> {
                    pausedForCache = value
                    if (value && _state.value is EngineState.Playing) {
                        _state.value = EngineState.Buffering
                    }
                    maybeEmitPlaying()
                }
            }
        }

        override fun eventProperty(property: String, value: Long) {
            if (released) return
            if (property == "cache-buffering-state") {
                cacheBufferingPercent = value
            }
        }

        override fun eventProperty(property: String, value: String) {
            if (released) return
            if (property == "hwdec-current") {
                // Generic decoder name only (e.g. mediacodec / no);
                // safe for diagnostics, never stream data.
                hwdecCurrent = value
            }
        }

        override fun eventProperty(property: String) {
            // No-value notification (node properties such as
            // demuxer-cache-state): the value is polled on demand in
            // on the event thread.
            Unit
        }
    }

    override fun attachSurface(surface: Surface?) {
        if (released) return
        val validSurface = surface?.takeIf { it.isValid }
        if (surface != null && validSurface == null) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-surface-invalid",
                mapOf("engine" to "MPV"),
            )
        }
        intentionalDetach = validSurface == null
        if (pendingSurface !== validSurface) {
            // A recreated surface has rendered nothing yet, even if
            // the previous surface had: reset the video proof.
            voConfigured = false
            timeAdvanced = false
            lastTimePosSec = positionMsCache / 1_000.0
            if (validSurface != null && _state.value is EngineState.Playing) {
                _state.value = EngineState.Buffering
            }
        }
        pendingSurface = validSurface
        val instance = mpv ?: return // attached in prepare() once created
        scope.launch {
            if (released || mpv !== instance) return@launch
            runCatching {
                if (validSurface != null) {
                    instance.attachSurface(validSurface)
                    // Skill order: force-window after attachSurface.
                    instance.setOptionString("force-window", "yes")
                    instance.setOptionString("vo", "gpu")
                } else {
                    instance.detachSurface()
                }
            }
        }
    }

    override fun prepare(item: PlaybackItem, startPositionMs: Long) {
        check(!released) { "MpvEngine used after release()" }
        currentItem = item
        val generation = ++prepareGeneration
        // Reset the per-attempt proof before anything can race it.
        startFileSeen = false
        fileLoaded = false
        playbackRestarted = false
        timeAdvanced = false
        voConfigured = false
        paused = false
        pausedForCache = false
        intentionalDetach = pendingSurface?.isValid != true
        pendingSeekMs = if (item.isLive) 0L else startPositionMs.coerceAtLeast(0L)
        positionMsCache = pendingSeekMs
        durationMsCache = 0L
        lastTimePosSec = -1.0
        cacheBufferingPercent = -1L
        videoWidth = -1
        videoHeight = -1
        _state.value = EngineState.Preparing

        if (Build.VERSION.SDK_INT < MIN_API) {
            // libmpv AAR needs API 26; never touch the native
            // library below it.
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-api-too-old",
                mapOf(
                    "engine" to "MPV",
                    "sdkInt" to Build.VERSION.SDK_INT.toString(),
                    "live" to item.isLive.toString(),
                ),
                attachScreenshot = false,
            )
            _state.value = EngineState.Error(
                PlaybackError.EngineUnavailable("mpv-requires-api-26"),
            )
            return
        }
        if (pendingSurface?.isValid != true) {
            pendingSurface = null
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-surface-missing",
                mapOf("engine" to "MPV", "live" to item.isLive.toString()),
            )
        }
        scope.launch { prepareOnEngineThread(item, generation) }
    }

    /** Runs on the serial engine thread; may block on native calls. */
    private fun prepareOnEngineThread(item: PlaybackItem, generation: Int) {
        // A superseded prepare must never load its stale item.
        if (released || generation != prepareGeneration) return
        val instance = ensureMpv() ?: return // error state already set
        if (released || generation != prepareGeneration) return
        val settings = SettingsStore(appContext)
        val result = runCatching {
            // Settings that can change between items are re-applied
            // as properties before every loadfile (same-engine retry
            // included), so a reused core never plays stale values.
            instance.setPropertyString(
                "hwdec", if (settings.hwDecode) "mediacodec" else "no",
            )
            instance.setPropertyString(
                "user-agent",
                com.aurumtv.app.data.PlaylistOptions
                    .effectiveUserAgent(item.userAgent),
            )
            val (cacheSecs, maxBytes) = cacheProfile(settings)
            instance.setPropertyDouble("cache-secs", cacheSecs)
            // Re-apply readahead on every prepare: it was init-only,
            // so a reused core could starve after loadfile replace
            // (field 2026-12-03: mpv opens but stutters). Same value
            // as the user's buffer profile; no extra connection.
            instance.setPropertyDouble("demuxer-readahead-secs", cacheSecs)
            instance.setPropertyLongCompat("demuxer-max-bytes", maxBytes)
            // Timeshift toggle truly gates the seek-back buffer;
            // when on, capped at 200 MB (owner 2026-12-02).
            instance.setPropertyLongCompat(
                "demuxer-max-back-bytes",
                if (settings.timeshiftEnabled) DEMUXER_MAX_BACK_BYTES else 0L,
            )
            instance.setPropertyDouble(
                "audio-delay", settings.audioDelayMs / 1_000.0,
            )
            instance.setPropertyDouble(
                "sub-delay", settings.subtitleOffsetMs / 1_000.0,
            )
            instance.setPropertyBoolean("pause", false)
            instance.setPropertyDouble("volume", volumePercent.toDouble())
            // The URL goes to mpv only — never to a log or report.
            // Live starts at the live edge (no seek); VOD resume is
            // applied on FILE_LOADED via pendingSeekMs.
            instance.commandWithResult(arrayOf("loadfile", item.url, "replace"))
        }
        val code = result.getOrNull()
        if (code == null || code != 0) {
            if (!released && generation == prepareGeneration) {
                _state.value = EngineState.Error(
                    PlaybackError.Unknown("mpv-loadfile-failed-${code ?: -1}"),
                )
            }
        }
    }

    /**
     * Create + configure + init the core once; reuse it for every
     * later prepare (retry on the same engine). Returns null after
     * setting a generic error state when creation fails.
     */
    private fun ensureMpv(): MPVLib? {
        mpv?.let { return it }
        val settings = SettingsStore(appContext)
        val created: MPVLib? = try {
            MPVLib.create(appContext)
        } catch (throwable: Throwable) {
            // UnsatisfiedLinkError / IllegalStateException etc.: the
            // library cannot run here. Generic class name only.
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-create-failed",
                mapOf(
                    "engine" to "MPV",
                    "errorClass" to throwable.javaClass.simpleName,
                ),
                attachScreenshot = false,
            )
            null
        }
        if (created == null) {
            if (!released) {
                _state.value = EngineState.Error(
                    PlaybackError.EngineUnavailable("mpv-create-failed"),
                )
            }
            return null
        }
        val configured = runCatching {
            // Privacy first: verbose mpv logs contain opened URLs.
            created.setLogcatLevel(MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN)
            // Options BEFORE init(), README order for Android.
            created.setOptionString("gpu-context", "android")
            created.setOptionString("vo", "gpu")
            created.setOptionString(
                "hwdec", if (settings.hwDecode) "mediacodec" else "no",
            )
            created.setOptionString("user-agent", com.aurumtv.app.data.PlaylistOptions.effectiveUserAgent(currentItem?.userAgent))
            // Cache from the user's buffer profile; live latency
            // is a floor for cache-secs.
            created.setOptionString("cache", "yes")
            val (cacheSecs, maxBytes) = cacheProfile(settings)
            created.setOptionString(
                "cache-secs", formatSeconds(cacheSecs),
            )
            created.setOptionString("demuxer-max-bytes", maxBytes.toString())
            created.setOptionString(
                "demuxer-max-back-bytes", DEMUXER_MAX_BACK_BYTES.toString(),
            )
            created.setOptionString(
                "demuxer-readahead-secs", formatSeconds(cacheSecs),
            )
            created.setOptionString(
                "stream-buffer-size", STREAM_BUFFER_BYTES.toString(),
            )
            created.setOptionString(
                "network-timeout", NETWORK_TIMEOUT_SEC.toString(),
            )
            // TLS verification stays at its secure default.
            created.setOptionString("tls-verify", "yes")
            // Privacy: http-header-fields is deliberately left
            // unset — no CMCD, no session-correlation identifier.
                        created.setOptionString("volume", volumePercent.toString())
            created.setOptionString(
                "audio-delay", formatSeconds(settings.audioDelayMs / 1_000.0),
            )
            created.setOptionString(
                "sub-delay", formatSeconds(settings.subtitleOffsetMs / 1_000.0),
            )
            // Survive EOF/error for same-engine re-prepare; never
            // hold the last frame as a fake "playing" state.
            created.setOptionString("idle", "yes")
            created.setOptionString("keep-open", "no")
            created.setOptionString("pause", "no")
            created.setOptionString("vid", "auto")
            created.setOptionString("aid", "auto")
            // Subtitles off until the user selects a track.
            created.setOptionString("sid", "no")
            // Embedded player: no on-screen controller, no scripts.
            created.setOptionString("osc", "no")
            created.setOptionString("load-scripts", "no")
            created.setOptionString("ytdl", "no")
            created.addObserver(observer)
            created.init()
            observeProofProperties(created)
            // Attach the surface the Controller already handed us,
            // then force-window per the skill order.
            pendingSurface?.takeIf { it.isValid }?.let { surface ->
                created.attachSurface(surface)
                created.setOptionString("force-window", "yes")
                created.setOptionString("vo", "gpu")
            }
        }
        if (configured.isFailure) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-init-failed",
                mapOf(
                    "engine" to "MPV",
                    "errorClass" to
                        (configured.exceptionOrNull()?.javaClass?.simpleName ?: "unknown"),
                ),
                attachScreenshot = false,
            )
            // Never leak a half-initialised core; destroy off the
            // observer thread (this is the engine thread).
            runCatching { created.removeObserver(observer) }
            runCatching { created.detachSurface() }
            runCatching { created.destroy() }
            if (!released) {
                _state.value = EngineState.Error(
                    PlaybackError.EngineUnavailable("mpv-init-failed"),
                )
            }
            return null
        }
        if (released) {
            runCatching { created.removeObserver(observer) }
            runCatching { created.detachSurface() }
            runCatching { created.destroy() }
            return null
        }
        mpv = created
        return created
    }

    private fun observeProofProperties(instance: MPVLib) {
        instance.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        instance.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        instance.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty("vo-configured", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty(
            "cache-buffering-state", MPVLib.MpvFormat.MPV_FORMAT_INT64,
        )
        instance.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        // Observed so changes are known to exist; the node value is
        instance.observeProperty(
            "demuxer-cache-state", MPVLib.MpvFormat.MPV_FORMAT_NODE,
        )
    }

    override fun play() {
        scope.launch {
            if (!released) runCatching {
                mpv?.setPropertyBoolean("pause", false)
            }
        }
    }

    override fun pause() {
        scope.launch {
            if (!released) runCatching {
                mpv?.setPropertyBoolean("pause", true)
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        // Live seek is Timeshift (active, 200 MB back buffer).
        val targetMs = positionMs.coerceAtLeast(0L)
        if (!fileLoaded) {
            pendingSeekMs = targetMs
            positionMsCache = targetMs
            return
        }
        scope.launch {
            if (released) return@launch
            // A seek must re-prove advancing time from the new spot.
            timeAdvanced = false
            lastTimePosSec = targetMs / 1_000.0
            positionMsCache = targetMs
            runCatching {
                mpv?.command(
                    arrayOf(
                        "seek", formatSeconds(targetMs / 1_000.0),
                        "absolute+exact",
                    ),
                )
            }
        }
    }

    override fun setVolumePercent(percent: Int) {
        // mpv volume scale with volume-max=200: 0-100 player volume,
        // 100-200 internal gain (android-volume-boost), same range
        // the Controller hands every engine.
        volumePercent = percent.coerceIn(0, 100)
        scope.launch {
            if (!released) runCatching {
                mpv?.setPropertyDouble("volume", volumePercent.toDouble())
            }
        }
    }

    override fun positionMs(): Long = positionMsCache

    override fun durationMs(): Long = durationMsCache

    override fun chapters(): List<EngineChapter> {
        val instance = mpv ?: return emptyList()
        if (released) return emptyList()
        return runCatching {
            val raw = instance.getPropertyNode("chapter-list").list.orEmpty()
                .mapNotNull { chapter ->
                    val startSeconds = chapter["time"]?.double
                        ?: return@mapNotNull null
                    EngineChapter(
                        title = chapter["title"]?.string,
                        startMs = (startSeconds * 1_000.0).toLong(),
                        endMs = 0L,
                    )
                }
                .sortedBy { it.startMs }
            raw.mapIndexedNotNull { index, chapter ->
                val endMs = raw.getOrNull(index + 1)?.startMs
                    ?: durationMsCache
                if (endMs > chapter.startMs) chapter.copy(endMs = endMs)
                else null
            }
        }.getOrDefault(emptyList())
    }

    override fun audioTracks(): List<EngineTrack> = tracksOfType("audio", "Audio")

    override fun subtitleTracks(): List<EngineTrack> = tracksOfType("sub", "Subtitle")

    /**
     * Real tracks from the structured `track-list` node. Labels are
     * display text for the track menu ONLY — stream-provided, so
     * they are never logged or reported.
     */
    private fun tracksOfType(type: String, fallbackPrefix: String): List<EngineTrack> {
        val instance = mpv ?: return emptyList()
        if (released) return emptyList()
        return runCatching {
            instance.getPropertyNode("track-list").list.orEmpty()
                .filter { it["type"]?.string == type }
                .mapIndexedNotNull { index, track ->
                    val trackId = track["id"]?.long ?: return@mapIndexedNotNull null
                    EngineTrack(
                        id = trackId.toString(),
                        label = track["title"]?.string?.takeIf { it.isNotBlank() }
                            ?: "$fallbackPrefix ${index + 1}",
                        language = track["lang"]?.string?.takeIf { it.isNotBlank() },
                        selected = track["selected"]?.boolean == true,
                    )
                }
        }.getOrElse {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "player", "mpv-tracks-unavailable",
                mapOf("engine" to "MPV", "trackType" to type),
            )
            emptyList()
        }
    }

    override fun selectAudioTrack(id: String) {
        val trackId = id.toIntOrNull() ?: return
        scope.launch {
            if (!released) runCatching { mpv?.setPropertyInt("aid", trackId) }
        }
    }

    override fun selectSubtitleTrack(id: String?) {
        scope.launch {
            if (released) return@launch
            runCatching {
                val instance = mpv ?: return@runCatching
                val trackId = id?.toIntOrNull()
                if (trackId == null) {
                    instance.setPropertyString("sid", "no")
                } else {
                    instance.setPropertyInt("sid", trackId)
                }
            }
        }
    }

    /** mpv exposes no Android audio session id — honest 0, no fake EQ attach. */
    override fun audioSessionId(): Int = 0

    override fun prepareDiagnostic(): Map<String, String> = mapOf(
        "engineState" to _state.value.javaClass.simpleName,
        "startFileSeen" to startFileSeen.toString(),
        "fileLoaded" to fileLoaded.toString(),
        "playbackRestarted" to playbackRestarted.toString(),
        "timeAdvanced" to timeAdvanced.toString(),
        "voConfigured" to voConfigured.toString(),
        "paused" to paused.toString(),
        "pausedForCache" to pausedForCache.toString(),
        "cacheBufferingPercent" to cacheBufferingPercent.toString(),
        "positionMs" to positionMsCache.toString(),
        "durationMs" to durationMsCache.toString(),
        "width" to videoWidth.toString(),
        "height" to videoHeight.toString(),
        "hwdecCurrent" to hwdecCurrent,
        "sdkInt" to Build.VERSION.SDK_INT.toString(),
        "audioPlaying" to (fileLoaded && timeAdvanced).toString(),
    )

    override fun release() {
        if (released) return
        intentionalDetach = true
        released = true
        val instance = mpv
        mpv = null
        pendingSurface = null
        scope.cancel()
        _state.value = EngineState.Released
        if (instance != null) {
            // Detach surface first, then destroy — always on a
            // background thread, never from an observer callback,
            // never awaited. Idempotent: a second release() returns
            // above, and MPVLib.destroy() itself is a no-op repeat.
            teardownScope.launch {
                runCatching { instance.removeObserver(observer) }
                runCatching { instance.detachSurface() }
                runCatching { instance.destroy() }
            }
        }
    }

    // ---- internals ----

    /**
     * Emit Playing only with video proof: FILE_LOADED + advancing
     * time-pos + vo-configured + valid surface, not paused, not
     * paused-for-cache. Any missing piece keeps Buffering until the
     * Controller deadline instead of claiming success on audio alone.
     */
    private fun maybeEmitPlaying() {
        if (released || !fileLoaded || !timeAdvanced || !voConfigured ||
            paused || pausedForCache ||
            pendingSurface?.isValid != true ||
            _state.value is EngineState.Playing ||
            _state.value is EngineState.Paused ||
            _state.value is EngineState.Error ||
            _state.value is EngineState.Ended ||
            _state.value is EngineState.Released
        ) return
        _state.value = EngineState.Playing
    }

    private fun applyPendingSeekAndVolume() {
        val seekMs = pendingSeekMs
        pendingSeekMs = 0L
        scope.launch {
            if (released) return@launch
            runCatching {
                val instance = mpv ?: return@runCatching
                instance.setPropertyDouble("volume", volumePercent.toDouble())
                if (seekMs > 0L && currentItem?.isLive != true) {
                    timeAdvanced = false
                    lastTimePosSec = seekMs / 1_000.0
                    instance.command(
                        arrayOf(
                            "seek", formatSeconds(seekMs / 1_000.0),
                            "absolute+exact",
                        ),
                    )
                }
            }
        }
    }

    /** Cache cached video dimensions from `video-params` (generic numbers only). */
    private fun refreshVideoParams() {
        val instance = mpv ?: return
        runCatching {
            val params = instance.getPropertyNode("video-params")
            val w = (params["w"]?.long ?: params["dw"]?.long)?.toInt() ?: -1
            val h = (params["h"]?.long ?: params["dh"]?.long)?.toInt() ?: -1
            if (w > 0 && h > 0) {
                videoWidth = w
                videoHeight = h
                LiveStabilityProbe.markVerified(appContext, 151, "MPV")
            }
        }
    }

    /** Re-read proof properties after a queue overflow. */
    private fun refreshProofProperties() {
        val instance = mpv ?: return
        runCatching {
            voConfigured = instance.getPropertyBoolean("vo-configured") ?: voConfigured
            paused = instance.getPropertyBoolean("pause") ?: paused
            pausedForCache =
                instance.getPropertyBoolean("paused-for-cache") ?: pausedForCache
            instance.getPropertyDouble("duration")?.let {
                durationMsCache = (it * 1_000.0).roundToLong().coerceAtLeast(0L)
            }
        }
        maybeEmitPlaying()
    }

    /**
     * Generic END_FILE/ERROR classification from the mpv error code
     * and context only. HTTP status is not exposed by libmpv, so no
     * 884 (or any HTTP) detection is claimed here — partial by
     * design; the engine itself never retries, so nothing hammers a
     * refusing source from this layer.
     */
    private fun classifyEndFileError(error: Int): PlaybackError = when (error) {
        MPVLib.MpvError.MPV_ERROR_UNKNOWN_FORMAT,
        MPVLib.MpvError.MPV_ERROR_UNSUPPORTED ->
 PlaybackError.Decoder("mpv-error-$error")
        MPVLib.MpvError.MPV_ERROR_VO_INIT_FAILED,
        MPVLib.MpvError.MPV_ERROR_AO_INIT_FAILED ->
 PlaybackError.EngineCrash("mpv-error-$error")
        else -> if (fileLoaded) {
            // Mid-playback failure: transient until proven otherwise.
            PlaybackError.TransientNetwork("mpv-error-$error")
        } else {
            // Never loaded: dead/unreachable/refused source.
            PlaybackError.SourceDead("mpv-error-$error")
        }
    }

    /**
     * Buffer profile → (cache-secs, demuxer-max-bytes), mirroring
     * the ExoPlayer durations; live latency raises the floor.
     */
    private fun cacheProfile(settings: SettingsStore): Pair<Double, Long> {
        val (secs, bytes) = when (settings.bufferProfile) {
            "petit" -> 15.0 to 64L * MIB
            "grand" -> 90.0 to 384L * MIB
            "tres_grand" -> 120.0 to 512L * MIB
            else -> 50.0 to 192L * MIB
        }
        return maxOf(secs, settings.liveLatencySeconds.toDouble()) to bytes
    }

    private fun formatSeconds(seconds: Double): String =
        String.format(Locale.US, "%.3f", seconds)

    private companion object {
        /** libmpv AAR minimum API (Android 8.0); app minSdk is 23. */
        const val MIN_API = 26
        const val MIB = 1024L * 1024L
        /** Timeshift seek-back cap: 200 MB (owner 2026-12-02). */
        const val DEMUXER_MAX_BACK_BYTES = 200L * MIB
        const val STREAM_BUFFER_BYTES = 2L * MIB
        const val NETWORK_TIMEOUT_SEC = 20
        const val TIME_ADVANCE_EPSILON_SEC = 0.01
    }
}

/**
 * `demuxer-max-bytes` is an int64 property; MPVLib has no
 * setPropertyLong, so set it through the string form, which mpv
 * parses for numeric properties.
 */
private fun MPVLib.setPropertyLongCompat(name: String, value: Long) {
    setPropertyString(name, value.toString())
}
