package com.aurumtv.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ChannelEntity
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import androidx.media3.ui.SubtitleView
import com.aurumtv.app.player.EngineMode
import com.aurumtv.app.player.EngineTrack
import com.aurumtv.app.player.PlaybackItem
import com.aurumtv.app.player.StabilityMissingPolicy
import com.aurumtv.app.player.PlaybackService
import com.aurumtv.app.player.PlayerController
import com.aurumtv.app.player.PlayerState
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.settings.AudioFxManager
import com.aurumtv.app.settings.SleepTimer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Player (prototype #player): picture 100% x 100%, controls overlay,
 * ONE merged play/pause button CENTER, −10 s left / +10 s right with
 * the 56 px gap, back arrow next to the channel name, auto-hide ALL
 * controls after 3 s, bottom row [Sous-titres · …] [ℹ Infos] [Audio · …]
 * [blue] [green] [time] + progress bar above it.
 *
 * Keys (plan §3.12, decisions 20–33): OK = play/pause when controls
 * are visible, popup lists when hidden (live only); long-press OK =
 * last watched channel (D23); ↑/↓ = next/previous channel (live) or
 * show controls (VOD, D44); ←/→ = ∓10 s, long-press ←/→ = ±60 s
 * (D26); digits 0–9 = per-package numbering (D24); MENU = audio +
 * subtitles menu (D25); INFO = info panel (D32); Blue = next audio
 * track, Green = subtitles toggle (D33); BACK = return to the list
 * (D20 — focus memory restores the same element). NO double-tap
 * anywhere (D27 — cancelled). Phone: horizontal swipe ±10 s,
 * left-half vertical swipe = zap, right-half = volume, long-press
 * centre (controls hidden) = popup lists (D31).
 *
 * Track model: the menu lists the REAL audio/subtitle tracks of the
 * current stream (PlayerController.audioTracks()/subtitleTracks(),
 * plus an Off row for subtitles) and selection switches the active
 * engine's track. Track labels are display-only — never logged or
 * reported. An empty list is shown honestly (no fake FR/EN/AR rows).
 */
class PlayerActivity : AurumActivity() {

    private lateinit var controller: PlayerController
    private var playbackStarted: Boolean = false
    private lateinit var surfaceView: View
    private lateinit var controlsRoot: View
    private lateinit var btnPlayPause: ImageView
    private lateinit var playerProgress: ProgressBar
    private lateinit var timeCur: TextView
    private lateinit var timeTotal: TextView
    private lateinit var playerTime: TextView
    private lateinit var pbtnSubtitles: Button
    private lateinit var pbtnAudio: Button
    private lateinit var playerBuffering: View
    private lateinit var volHud: View
    private lateinit var digitHud: TextView
    private lateinit var popupListsRoot: View
    private lateinit var rvPopupCats: RecyclerView
    private lateinit var rvPopupLists: RecyclerView
    private lateinit var trackMenuRoot: View
    private lateinit var rvTracks: RecyclerView
    private lateinit var rvSubs: RecyclerView
    private lateinit var infoPanelRoot: View
    private lateinit var playerErrorRoot: View
    private lateinit var playerErrorMsg: TextView

    private var url: String = ""
    private var title: String = ""
    private var isLive: Boolean = true
    private var contentKind: String = M3uParser.ContentKind.CHANNEL.name
    private var contentId: String = ""
    private var profileId: String = ""
    private var playlistUserAgent: String? = null
    private var playlistStreamFormat: String = "asis"
    private var playlistOptionsJob: Job? = null
    private var sleepReceiverRegistered = false
    private val sleepTimerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SleepTimer.ACTION_TIMER_STOP) {
                SleepTimer.cancel(this@PlayerActivity)
                controller.pause()
                btnPlayPause.setImageResource(R.drawable.ic_play)
            }
        }
    }
    private var resumePositionMs: Long = 0L
    private var resumed = false

    private var packageChannels: List<ChannelEntity> = emptyList()
    private var currentPackageId: String = ""
    private var currentIndex: Int = -1
    private var packageName: String = ""

    // Real tracks of the current stream, refreshed from the controller.
    // chosen* remember the user's pick so the menu checkmark and button
    // labels update immediately, before the engine confirms selection.
    private var lastAudioTracks: List<EngineTrack> = emptyList()
    private var lastSubTracks: List<EngineTrack> = emptyList()
    private var chosenAudioId: String? = null
    private var chosenSubId: String? = null
    private var subOffChosen: Boolean = false

    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hideControls() }
    private var controlsVisible = true

    private var digitBuffer: String = ""
    private var digitJob: Job? = null
    private var tickerJob: Job? = null

    private var leftDownAt = 0L
    private var leftLongFired = false
    private var rightDownAt = 0L
    private var rightLongFired = false

    private val popupCatAdapter = ListRowAdapter(
        onFocus = { item, _ -> onPopupCatFocused(item) },
        onClick = { item, _ -> onPopupCatFocused(item) },
    )
    private val popupListAdapter = ListRowAdapter(
        onFocus = { _, _ -> },
        onClick = { item, _ -> onPopupChannelClicked(item) },
    )
    private val trackAdapter = MgmtAdapter { row -> onTrackRow(row) }
    private val subAdapter = MgmtAdapter { row -> onSubRow(row) }

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var pausedByAudioFocus: Boolean = false
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (::controller.isInitialized) {
                    pausedByAudioFocus = true
                    controller.pause()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pausedByAudioFocus && ::controller.isInitialized) {
                    pausedByAudioFocus = false
                    controller.resume()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Unit
        }
    }
    private var audioFocusRequest: android.media.AudioFocusRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Technique 130: keep screen on during full playback.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        url = intent.getStringExtra(NavArgs.EXTRA_URL).orEmpty()
        title = intent.getStringExtra(NavArgs.EXTRA_TITLE).orEmpty()
        isLive = intent.getBooleanExtra(NavArgs.EXTRA_IS_LIVE, true)
        contentKind = intent.getStringExtra(NavArgs.EXTRA_CONTENT_KIND)
            ?: M3uParser.ContentKind.CHANNEL.name
        contentId = intent.getStringExtra(NavArgs.EXTRA_CHANNEL_ID).orEmpty()
        profileId = intent.getStringExtra(NavArgs.EXTRA_PROFILE_ID).orEmpty()
        resumePositionMs = intent.getLongExtra(NavArgs.EXTRA_POSITION_MS, 0L)
        surfaceView = findViewById(R.id.playerSurface)
        controlsRoot = findViewById(R.id.controlsRoot)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        playerProgress = findViewById(R.id.playerProgress)
        timeCur = findViewById(R.id.timeCur)
        timeTotal = findViewById(R.id.timeTotal)
        playerTime = findViewById(R.id.playerTime)
        pbtnSubtitles = findViewById(R.id.pbtnSubtitles)
        pbtnAudio = findViewById(R.id.pbtnAudio)
        playerBuffering = findViewById(R.id.playerBuffering)
        volHud = findViewById(R.id.volHud)
        digitHud = findViewById(R.id.digitHud)
        popupListsRoot = findViewById(R.id.popupListsRoot)
        rvPopupCats = findViewById(R.id.rvPopupCats)
        rvPopupLists = findViewById(R.id.rvPopupLists)
        trackMenuRoot = findViewById(R.id.trackMenuRoot)
        rvTracks = findViewById(R.id.rvTracks)
        rvSubs = findViewById(R.id.rvSubs)
        infoPanelRoot = findViewById(R.id.infoPanelRoot)
        playerErrorRoot = findViewById(R.id.playerErrorRoot)
        playerErrorMsg = findViewById(R.id.playerErrorMsg)
        // Overlay panels: width capped by vw, max-height 88% of the
        // viewport with internal scrolling (prototype .tm-panel /
        // .info-card) — never clipped on short landscape phones.
        FirstScreenResponsive.bindOverlayPanel(
            window.decorView, findViewById(R.id.trackMenuPanel), 520f, 0.94f, 0.88f,
        )
        FirstScreenResponsive.bindOverlayPanel(
            window.decorView, findViewById(R.id.infoPanel), 520f, 0.92f, 0.88f,
        )
        FirstScreenResponsive.bindOverlayPanel(
            window.decorView, findViewById(R.id.playerErrorPanel), 520f, 0.94f, 0.88f,
        )

        findViewById<TextView>(R.id.playerTitle).text = title
        findViewById<ImageView>(R.id.btnPlayerBack).setOnClickListener { finish() }
        findViewById<ImageView>(R.id.btnRewind).setOnClickListener { seekBy(-10) }
        findViewById<ImageView>(R.id.btnForward).setOnClickListener { seekBy(10) }
        btnPlayPause.setOnClickListener { onPlayPausePressed() }
        findViewById<Button>(R.id.pbtnInfo).setOnClickListener { toggleInfoPanel() }
        pbtnSubtitles.setOnClickListener { openTrackMenu() }
        pbtnAudio.setOnClickListener { openTrackMenu() }
        findViewById<View>(R.id.pbtnBlue).setOnClickListener { cycleAudioTrack() }
        findViewById<View>(R.id.pbtnGreen).setOnClickListener { toggleSubtitles() }
        findViewById<Button>(R.id.btnPlayerRetry).setOnClickListener { retryPlayback() }

        popupCatAdapter.onHighlighted = { popupListAdapter.clearHighlight() }
        popupListAdapter.onHighlighted = { popupCatAdapter.clearHighlight() }
        trackAdapter.onHighlighted = { subAdapter.clearHighlight() }
        subAdapter.onHighlighted = { trackAdapter.clearHighlight() }
        rvPopupCats.layoutManager = LinearLayoutManager(this)
        rvPopupCats.adapter = popupCatAdapter
        rvPopupLists.layoutManager = LinearLayoutManager(this)
        rvPopupLists.adapter = popupListAdapter
        rvTracks.layoutManager = LinearLayoutManager(this)
        rvTracks.adapter = trackAdapter
        rvSubs.layoutManager = LinearLayoutManager(this)
        rvSubs.adapter = subAdapter

        // Long-press OK = last watched channel (D23) — on the centre controls.
        registerLongPress(btnPlayPause) { openLastWatched(); true }
        registerLongPress(findViewById(R.id.btnRewind)) { openLastWatched(); true }
        registerLongPress(findViewById(R.id.btnForward)) { openLastWatched(); true }

        setupTouchGestures(findViewById(R.id.tapArea))
        syncTrackButtons()

        // Engine from the settings (engine #1).
        val settings = UiData.settings(this)
        val engineMode = EngineMode.fromSetting(settings.engineMode)
        controller = PlayerController(this)
        requestAudioFocus()
        controller.setEngine(engineMode)
        controller.setVolumePercent(100)
        runCatching {
            val filter = IntentFilter(SleepTimer.ACTION_TIMER_STOP)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(sleepTimerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(sleepTimerReceiver, filter)
            }
            sleepReceiverRegistered = true
        }
        // ExoPlayer draws subtitle cues into this overlay; VLC renders
        // subtitles natively. Re-applied by the controller for each new playback.
        controller.attachSubtitleView(findViewById<SubtitleView>(R.id.subtitleView))
        (surfaceView as android.view.SurfaceView).holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                // No fixed surface buffer: a 1920x1080 cap can make
                // 4K decoder configure fail on some SoCs. Layout stays
                // fullscreen/landscape; decoder chooses native size.
                controller.attachSurface(holder.surface)
                // First surface starts playback; a recreated surface
                // (background return) only re-attaches — restarting
                // would lose VOD position and re-hammer the source.
                if (!playbackStarted) {
                    playbackStarted = true
                    // Per-playlist UA/format must load before first play.
                    lifecycleScope.launch {
                        playlistOptionsJob?.join()
                        startPlayback()
                    }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                controller.detachSurface(holder.surface)
                // Normal when backgrounded; only a fault in foreground.
                if (!isFinishing && url.isNotEmpty() &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                ) {
                    ErrorReporter.reportTechnical(
                        this@PlayerActivity, ErrorReporter.TYPE_PLAYBACK_ERROR,
                        "player", "surface-destroyed",
                        mapOf("live" to isLive.toString(), "kind" to contentKind),
                    )
                }
            }
        })
        lifecycleScope.launch {
            controller.state().collect { state -> onPlayerState(state) }
        }
        if (isLive) loadPackageChannels()
        playlistOptionsJob = lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) {
                runCatching {
                    UiData.db(this@PlayerActivity).profileDao().byId(profileId)
                }.getOrNull()
            }
            playlistUserAgent = profile?.userAgent
            playlistStreamFormat = profile?.streamFormat ?: "asis"
        }
        // Initial focus: play/pause (task rule).
        focusSoon(btnPlayPause)
        scheduleHide()
    }

    // ------------------------------------------------------------------
    // Playback
    // ------------------------------------------------------------------

    private fun startPlayback() {
        playerErrorRoot.visibility = View.GONE
        // New item/engine: previous track ids and picks no longer apply.
        lastAudioTracks = emptyList()
        lastSubTracks = emptyList()
        chosenAudioId = null
        chosenSubId = null
        subOffChosen = false
        syncTrackButtons()
        // Refresh selected engine for zap/retry/next item; never mid-playback.
        controller.setEngine(EngineMode.fromSetting(UiData.settings(this).engineMode))
        controller.play(
            PlaybackItem(
                url = com.aurumtv.app.data.PlaylistOptions
                    .applyFormat(url, playlistStreamFormat),
                userAgent = playlistUserAgent,
                title = title,
                isLive = isLive,
                adjacentUrls = if (isLive && packageChannels.isNotEmpty() &&
                    currentIndex >= 0
                ) {
                    StabilityMissingPolicy.adjacentIndices(
                        currentIndex, packageChannels.size,
                    ).map {
                        com.aurumtv.app.data.PlaylistOptions
                            .applyFormat(packageChannels[it].url, playlistStreamFormat)
                    }
                } else {
                    emptyList()
                },
            ),
        )
        syncPlaybackService()
        tickerJob?.cancel()
        tickerJob = lifecycleScope.launch {
            while (true) {
                delay(500)
                updateProgress()
                val deadline = SleepTimer.deadlineElapsedMs(this@PlayerActivity)
                if (deadline > 0L) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val stopAt = SleepTimer.resolveStopAtElapsedMs(
                        deadline, isLive, controller.durationMs(),
                        controller.positionMs(), now,
                    )
                    if (now >= stopAt) {
                        SleepTimer.cancel(this@PlayerActivity)
                        controller.pause()
                        btnPlayPause.setImageResource(R.drawable.ic_play)
                    }
                }
            }
        }
    }

    /**
     * Background playback foreground service: started on play/playing
     * only when the setting is on; when off it is never started (and
     * stopped here in case the setting was just turned off).
     */
    private fun syncPlaybackService() {
        if (UiData.settings(this).backgroundPlayback) {
            PlaybackService.start(this)
        } else {
            if (sleepReceiverRegistered) {
            runCatching { unregisterReceiver(sleepTimerReceiver) }
            sleepReceiverRegistered = false
        }
        PlaybackService.stop(this)
        }
    }

    private fun retryPlayback() {
        // User-initiated retry only — never an automatic retry loop
        // (three-layer-recovery skill).
        startPlayback()
    }

    private fun onPlayerState(state: PlayerState) {
        when (state) {
            is PlayerState.Playing -> {
                syncPlaybackService()
                playerBuffering.visibility = View.GONE
                playerErrorRoot.visibility = View.GONE
                btnPlayPause.setImageResource(R.drawable.ic_pause)
                // Tracks are enumerable now; labels follow the real stream.
                refreshTrackLists()
                syncTrackButtons()
                maybeAttachEqualizer()
                findViewById<TextView>(R.id.playerSub)?.text = ""
                if (!resumed) {
                    resumed = true
                    maybeResume()
                }
                scheduleHide()
            }
            is PlayerState.Paused -> {
                if (sleepReceiverRegistered) {
            runCatching { unregisterReceiver(sleepTimerReceiver) }
            sleepReceiverRegistered = false
        }
        PlaybackService.stop(this)
                playerBuffering.visibility = View.GONE
                btnPlayPause.setImageResource(R.drawable.ic_play)
                showControls()
            }
            is PlayerState.Buffering -> {
                playerBuffering.visibility = View.VISIBLE
            }
            is PlayerState.Error -> {
                if (sleepReceiverRegistered) {
            runCatching { unregisterReceiver(sleepTimerReceiver) }
            sleepReceiverRegistered = false
        }
        PlaybackService.stop(this)
                playerBuffering.visibility = View.GONE
                playerErrorMsg.text = state.message
                playerErrorRoot.visibility = View.VISIBLE
                showControls()
            }
            is PlayerState.Ended -> {
                if (sleepReceiverRegistered) {
            runCatching { unregisterReceiver(sleepTimerReceiver) }
            sleepReceiverRegistered = false
        }
        PlaybackService.stop(this)
                playerBuffering.visibility = View.GONE
                btnPlayPause.setImageResource(R.drawable.ic_play)
                showControls()
            }
        }
    }

    /** Resume a VOD where it stopped (saved position or the intent extra). */
    private fun maybeResume() {
        if (isLive) return
        lifecycleScope.launch {
            val target = if (resumePositionMs > 0) {
                resumePositionMs
            } else {
                withContext(Dispatchers.IO) {
                    UiData.content(this@PlayerActivity).continueWatching()
                        .firstOrNull { it.contentKey == contentId }?.positionMs ?: 0L
                }
            }
            if (target > 0) controller.seekTo(target)
        }
    }

    private fun updateProgress() {
        if (isLive) {
            timeCur.text = getString(R.string.live_time)
            timeTotal.text = ""
            playerTime.text = ""
            playerProgress.progress = 0
            return
        }
        val pos = controller.positionMs()
        val dur = controller.durationMs()
        timeCur.text = formatTime(pos)
        timeTotal.text = formatTime(dur)
        playerTime.text = "${formatTime(pos)} / ${formatTime(dur)}"
        if (dur > 0) {
            playerProgress.max = 1000
            playerProgress.progress = ((pos * 1000) / dur).toInt().coerceIn(0, 1000)
        }
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun seekBy(seconds: Long) {
        controller.seekBy(seconds)
        showControls()
        updateProgress()
    }

    private fun onPlayPausePressed() {
        if (!controlsVisible) {
            // OK with hidden controls: popup lists (live) or show controls (VOD).
            if (isLive) openPopupLists() else showControls()
            return
        }
        controller.togglePlayPause()
        scheduleHide()
    }

    // ------------------------------------------------------------------
    // Controls auto-hide (3 s)
    // ------------------------------------------------------------------

    private fun showControls() {
        controlsVisible = true
        controlsRoot.visibility = View.VISIBLE
        hideHandler.removeCallbacks(hideRunnable)
        val focused = currentFocus
        if (focused == null || focused.id == R.id.tapArea ||
            !focused.isShown || !focused.isEnabled) {
            focusSoon(btnPlayPause)
        }
        scheduleHide()
    }

    private fun hideControls() {
        if (popupListsRoot.visibility == View.VISIBLE ||
            trackMenuRoot.visibility == View.VISIBLE ||
            infoPanelRoot.visibility == View.VISIBLE
        ) {
            return
        }
        controlsVisible = false
        // Move focus out before hiding: GONE on the focused control
        // left the player with no focus (field reports 2026-12-02).
        findViewById<View>(R.id.tapArea).requestFocus()
        controlsRoot.visibility = View.GONE
    }

    private fun scheduleHide() {
        hideHandler.removeCallbacks(hideRunnable)
        hideHandler.postDelayed(hideRunnable, UiConstants.CONTROLS_HIDE_MS)
    }

    // ------------------------------------------------------------------
    // Channels: zap, digits, popup lists
    // ------------------------------------------------------------------

    private fun loadPackageChannels() {
        lifecycleScope.launch {
            try {
            val data = withContext(Dispatchers.IO) {
                val store = UiData.content(this@PlayerActivity)
                val channel = store.channelById(contentId)
                val pkgId = channel?.packageId ?: ContentStore.ALL_PACKAGES_ID
                val pkg = store.packageById(pkgId)
                val all = mutableListOf<ChannelEntity>()
                var page = 0
                while (true) {
                    val batch = store.channelsByPackage(pkgId, page)
                    if (batch.isEmpty()) break
                    all += batch
                    if (batch.size < ContentStore.PAGE_SIZE) break
                    page++
                }
                Triple(all, pkgId, pkg?.let { it.displayNameOverride ?: it.name } ?: "")
            }
            packageChannels = data.first
            currentPackageId = data.second
            packageName = data.third
            currentIndex = packageChannels.indexOfFirst { it.id == contentId }
            if (currentIndex >= 0) {
                controller.preloadAdjacent(
                    StabilityMissingPolicy.adjacentIndices(
                        currentIndex, packageChannels.size,
                    ).map {
                        com.aurumtv.app.data.PlaylistOptions
                            .applyFormat(packageChannels[it].url, playlistStreamFormat)
                    },
                )
            }
            findViewById<TextView>(R.id.playerSub)?.text = packageName
            findViewById<View>(R.id.playerLivePill)?.visibility =
                if (isLive) View.VISIBLE else View.GONE
            if (packageChannels.isEmpty()) {
                ErrorReporter.reportTechnical(
                    this@PlayerActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                    "player", "empty-package-channels",
                    mapOf("kind" to "CHANNEL", "contentCount" to "0"),
                )
            }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@PlayerActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "player", "load-package-channels", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun zap(delta: Int) {
        if (!isLive || packageChannels.isEmpty()) {
            if (!isLive) showControls()
            return
        }
        val size = packageChannels.size
        val next = ((currentIndex + delta) % size + size) % size
        playChannel(packageChannels[next])
    }

    private fun playChannel(channel: ChannelEntity) {
        contentId = channel.id
        url = channel.url
        title = channel.displayNameOverride ?: channel.name
        currentIndex = packageChannels.indexOfFirst { it.id == channel.id }
        findViewById<TextView>(R.id.playerTitle).text = title
        resumed = false
        startPlayback()
        refreshPopupSelection()
    }

    private fun openLastWatched() {
        if (!isLive) return
        lifecycleScope.launch {
            try {
            val last = withContext(Dispatchers.IO) {
                val store = UiData.content(this@PlayerActivity)
                store.recentlyWatched()
                    .firstOrNull { it.kind == M3uParser.ContentKind.CHANNEL.name }
                    ?.let { store.channelById(it.contentKey) }
            }
            if (last == null) {
                ErrorReporter.reportTechnical(
                    this@PlayerActivity, ErrorReporter.TYPE_UI_ERROR,
                    "player", "last-watched-missing",
                    mapOf("kind" to "CHANNEL"),
                )
                return@launch
            }
            if (last.id != contentId) playChannel(last)
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@PlayerActivity, ErrorReporter.TYPE_UI_ERROR,
                    "player", "open-last-watched", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun onDigit(digit: Int) {
        digitBuffer += digit.toString()
        digitHud.text = digitBuffer
        digitHud.visibility = View.VISIBLE
        showControls()
        digitJob?.cancel()
        digitJob = lifecycleScope.launch {
            delay(UiConstants.DIGIT_TIMEOUT_MS)
            val number = digitBuffer.toIntOrNull()
            digitBuffer = ""
            digitHud.visibility = View.GONE
            if (number != null && isLive) {
                val channel = packageChannels.getOrNull(number - 1)
                if (channel != null) {
                    playChannel(channel)
                } else {
                    ErrorReporter.reportTechnical(
                        this@PlayerActivity, ErrorReporter.TYPE_UI_ERROR,
                        "player", "digit-channel-missing",
                        mapOf(
                            "kind" to "CHANNEL",
                            "contentCount" to packageChannels.size.toString(),
                        ),
                    )
                }
            }
        }
    }

    private fun openPopupLists() {
        if (!isLive) return
        popupListsRoot.visibility = View.VISIBLE
        showControls()
        lifecycleScope.launch {
            try {
            val cats = withContext(Dispatchers.IO) {
                val store = UiData.content(this@PlayerActivity)
                store.mergedPackages(M3uParser.ContentKind.CHANNEL)
            }
            val rows = listOf(
                ListRowAdapter.RowItem(ContentStore.ALL_PACKAGES_ID, getString(R.string.all_channels)),
            ) + cats.map {
                ListRowAdapter.RowItem(it.id, it.displayNameOverride ?: it.name)
            }
            popupCatAdapter.setItems(rows)
            showPopupChannels(currentPackageId)
            rvPopupCats.post { rvPopupCats.getChildAt(0)?.requestFocus() }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@PlayerActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "player", "open-popup-lists", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun onPopupCatFocused(item: ListRowAdapter.RowItem) {
        showPopupChannels(item.stableId)
    }

    private fun showPopupChannels(packageId: String) {
        lifecycleScope.launch {
            try {
            val channels = withContext(Dispatchers.IO) {
                val store = UiData.content(this@PlayerActivity)
                val all = mutableListOf<ChannelEntity>()
                var page = 0
                while (true) {
                    val batch = store.channelsByPackage(packageId, page)
                    if (batch.isEmpty()) break
                    all += batch
                    if (batch.size < ContentStore.PAGE_SIZE) break
                    page++
                }
                all
            }
            popupListAdapter.setItems(
                channels.map {
                    ListRowAdapter.RowItem(it.id, it.displayNameOverride ?: it.name)
                },
            )
            if (channels.isEmpty()) {
                ErrorReporter.reportTechnical(
                    this@PlayerActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                    "player", "empty-popup-channels",
                    mapOf("kind" to "CHANNEL", "contentCount" to "0"),
                )
            }
            refreshPopupSelection()
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@PlayerActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "player", "show-popup-channels", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun refreshPopupSelection() {
        // The playing channel is the selected row; D22 rules apply on click.
    }

    /** D22: first OK switches the channel (popup stays); second OK on the playing channel closes it. */
    private fun onPopupChannelClicked(item: ListRowAdapter.RowItem) {
        if (item.stableId == contentId) {
            popupListsRoot.visibility = View.GONE
            focusSoon(btnPlayPause)
            return
        }
        lifecycleScope.launch {
            try {
            val channel = withContext(Dispatchers.IO) {
                UiData.content(this@PlayerActivity).channelById(item.stableId)
            }
            if (channel == null) {
                ErrorReporter.reportTechnical(
                    this@PlayerActivity, ErrorReporter.TYPE_UI_ERROR,
                    "player", "popup-channel-missing",
                    mapOf("kind" to "CHANNEL"),
                )
                return@launch
            }
            // The channel may come from another package — reload the package context.
            if (channel.packageId != currentPackageId) loadPackageChannels()
            playChannel(channel)
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@PlayerActivity, ErrorReporter.TYPE_UI_ERROR,
                    "player", "open-popup-channel", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun closePopupLists() {
        popupListsRoot.visibility = View.GONE
        focusSoon(btnPlayPause)
    }

    // ------------------------------------------------------------------
    // Audio / subtitles menu (D25) + INFO panel (D32)
    // ------------------------------------------------------------------

    private fun refreshTrackLists() {
        lastAudioTracks = controller.audioTracks()
        lastSubTracks = controller.subtitleTracks()
    }

    /** The audio track the UI treats as current: user's pick, else engine's. */
    private fun currentAudioTrack(): EngineTrack? =
        lastAudioTracks.firstOrNull { it.id == chosenAudioId }
            ?: lastAudioTracks.firstOrNull { it.selected }

    /** The subtitle track the UI treats as current; null = off. */
    private fun currentSubTrack(): EngineTrack? = when {
        subOffChosen -> null
        chosenSubId != null -> lastSubTracks.firstOrNull { it.id == chosenSubId }
        else -> lastSubTracks.firstOrNull { it.selected }
    }

    private fun openTrackMenu() {
        refreshTrackLists()
        trackMenuRoot.visibility = View.VISIBLE
        showControls()
        // Real tracks only: an empty list stays empty (honest), no
        // hardcoded FR/EN/AR rows. Labels are display-only.
        val currentAudioId = currentAudioTrack()?.id
        trackAdapter.setItems(
            lastAudioTracks.map {
                MgmtAdapter.MgmtRow.Check(it.id, it.label, it.id == currentAudioId)
            },
        )
        val currentSubId = currentSubTrack()?.id
        subAdapter.setItems(
            listOf(
                MgmtAdapter.MgmtRow.Check(
                    SUB_OFF_ID, getString(R.string.sub_btn_off), currentSubId == null,
                ),
            ) + lastSubTracks.map {
                MgmtAdapter.MgmtRow.Check(it.id, it.label, it.id == currentSubId)
            },
        )
        rvTracks.post {
            (rvTracks.getChildAt(0) ?: rvSubs.getChildAt(0))?.requestFocus()
        }
    }

    private fun closeTrackMenu() {
        trackMenuRoot.visibility = View.GONE
        focusSoon(btnPlayPause)
    }

    private fun onTrackRow(row: MgmtAdapter.MgmtRow) {
        controller.selectAudioTrack(row.id)
        chosenAudioId = row.id
        syncTrackButtons()
        openTrackMenu()
    }

    private fun onSubRow(row: MgmtAdapter.MgmtRow) {
        if (row.id == SUB_OFF_ID) {
            controller.selectSubtitleTrack(null)
            chosenSubId = null
            subOffChosen = true
        } else {
            controller.selectSubtitleTrack(row.id)
            chosenSubId = row.id
            subOffChosen = false
        }
        syncTrackButtons()
        openTrackMenu()
    }

    /** Blue: next real audio track, wrapping (D33). */
    private fun cycleAudioTrack() {
        refreshTrackLists()
        if (lastAudioTracks.isNotEmpty()) {
            val i = lastAudioTracks.indexOfFirst { it.id == currentAudioTrack()?.id }
            val next = lastAudioTracks[(i + 1) % lastAudioTracks.size]
            controller.selectAudioTrack(next.id)
            chosenAudioId = next.id
        }
        syncTrackButtons()
        if (trackMenuRoot.visibility == View.VISIBLE) openTrackMenu()
        android.widget.Toast.makeText(this, pbtnAudio.text, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Green: subtitles off ↔ first real subtitle track (D33). */
    private fun toggleSubtitles() {
        refreshTrackLists()
        if (currentSubTrack() != null) {
            controller.selectSubtitleTrack(null)
            chosenSubId = null
            subOffChosen = true
        } else {
            val first = lastSubTracks.firstOrNull()
            if (first != null) {
                controller.selectSubtitleTrack(first.id)
                chosenSubId = first.id
                subOffChosen = false
            }
        }
        syncTrackButtons()
        if (trackMenuRoot.visibility == View.VISIBLE) openTrackMenu()
    }

    private fun syncTrackButtons() {
        val audioLabel = currentAudioTrack()?.label
        pbtnAudio.text = if (audioLabel == null) {
            getString(R.string.menu_audio)
        } else {
            getString(R.string.audio_btn, audioLabel)
        }
        val subLabel = currentSubTrack()?.label
        pbtnSubtitles.text = if (subLabel == null) {
            getString(R.string.sub_btn_off)
        } else {
            getString(R.string.sub_btn_off).substringBefore("·").trim() + " · $subLabel"
        }
    }

    /**
     * Equalizer attach (setting equalizer_enabled): effects attach to the
     * engine's audio session, once playback is actually playing. VLC
     * exposes no session id (0) — then nothing attaches, honestly.
     * Re-called on every Playing, so a new playback re-attaches to the
     * new session; AudioFxManager no-ops on the same session.
     */
    private fun maybeAttachEqualizer() {
        if (!UiData.settings(this).getBoolean("equalizer_enabled")) return
        val sessionId = controller.audioSessionId()
        if (sessionId != 0) AudioFxManager.get(this).attach(sessionId)
    }

    private fun toggleInfoPanel() {
        if (infoPanelRoot.visibility == View.VISIBLE) {
            infoPanelRoot.visibility = View.GONE
            focusSoon(btnPlayPause)
            return
        }
        findViewById<TextView>(R.id.infoName).text = title
        findViewById<TextView>(R.id.infoDesc).text = packageName
        findViewById<TextView>(R.id.infoPackage).text = packageName
        val numberView = findViewById<TextView>(R.id.infoNumber)
        if (isLive && currentIndex >= 0) {
            numberView.text = (currentIndex + 1).toString()
            numberView.visibility = View.VISIBLE
        } else {
            numberView.visibility = View.GONE
        }
        infoPanelRoot.visibility = View.VISIBLE
        showControls()
        infoPanelRoot.post { infoPanelRoot.requestFocus() }
    }

    // ------------------------------------------------------------------
    // Volume HUD (device volume keys)
    // ------------------------------------------------------------------

    private fun adjustVolume(up: Boolean) {
        val direction = if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val pct = if (max > 0) (cur * 100 / max) else 0
        findViewById<TextView>(R.id.volHudPct).text = "$pct%"
        findViewById<ProgressBar>(R.id.volHudBar).progress = pct
        volHud.visibility = View.VISIBLE
        showControls()
        volHud.postDelayed({ volHud.visibility = View.GONE }, 1500)
    }

    // ------------------------------------------------------------------
    // Touch gestures (D31, phone): swipe ±10 s, vertical zap / volume,
    // tap toggles controls, long-press centre (hidden) = popup lists.
    // ------------------------------------------------------------------

    private fun setupTouchGestures(view: View) {
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var moved = false
        val longPressRunnable = Runnable {
            if (!moved && !controlsVisible && isLive) openPopupLists()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downAt = System.currentTimeMillis()
                    moved = false
                    view.postDelayed(longPressRunnable, UiConstants.LONG_PRESS_MS)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(event.x - downX) > 24 || Math.abs(event.y - downY) > 24) {
                        moved = true
                        view.removeCallbacks(longPressRunnable)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(longPressRunnable)
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val dt = System.currentTimeMillis() - downAt
                    // 48dp swipe threshold (density-based, not raw px).
                    val thresholdPx = 48f * resources.displayMetrics.density
                    val seekSeconds = GestureLogic.horizontalSeekSeconds(dx, thresholdPx)
                    when {
                        seekSeconds != 0L && Math.abs(dx) > Math.abs(dy) -> {
                            seekBy(seekSeconds)
                        }
                        Math.abs(dy) > thresholdPx && Math.abs(dy) > Math.abs(dx) -> {
                            if (downX < view.width / 2) zap(if (dy < 0) 1 else -1)
                            else adjustVolume(dy < 0)
                        }
                        dt < 300 && !moved -> {
                            if (controlsVisible) hideControls() else showControls()
                        }
                    }
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    // ------------------------------------------------------------------
    // Keys
    // ------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val overlayOpen = popupListsRoot.visibility == View.VISIBLE ||
            trackMenuRoot.visibility == View.VISIBLE ||
            infoPanelRoot.visibility == View.VISIBLE
        if (!overlayOpen) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount == 0) {
                        leftDownAt = System.currentTimeMillis()
                        leftLongFired = false
                    } else if (!leftLongFired &&
                        System.currentTimeMillis() - leftDownAt >= UiConstants.LONG_PRESS_MS
                    ) {
                        leftLongFired = true
                        seekBy(-60)
                    }
                    if (!leftLongFired && event.repeatCount == 0) seekBy(-10)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.repeatCount == 0) {
                        rightDownAt = System.currentTimeMillis()
                        rightLongFired = false
                    } else if (!rightLongFired &&
                        System.currentTimeMillis() - rightDownAt >= UiConstants.LONG_PRESS_MS
                    ) {
                        rightLongFired = true
                        seekBy(60)
                    }
                    if (!rightLongFired && event.repeatCount == 0) seekBy(10)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (!controlsVisible) {
                        zap(1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!controlsVisible) {
                        zap(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.repeatCount == 0) controller.togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (event.repeatCount == 0) seekBy(10)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (event.repeatCount == 0) seekBy(-10)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    controller.pause()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    openTrackMenu()
                    return true
                }
                KeyEvent.KEYCODE_INFO -> {
                    toggleInfoPanel()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    adjustVolume(true)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    adjustVolume(false)
                    return true
                }
                else -> {
                    if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                        onDigit(keyCode - KeyEvent.KEYCODE_0)
                        return true
                    }
                    if (keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) {
                        onDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0)
                        return true
                    }
                }
            }
        }
        if (keyCode == KeyEvent.KEYCODE_MENU && overlayOpen) {
            closeTrackMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) leftLongFired = false
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) rightLongFired = false
        return super.onKeyUp(keyCode, event)
    }

    /** BACK closes one layer at a time, then returns to the list (D20). */
    override fun onAurumBack() {
        when {
            trackMenuRoot.visibility == View.VISIBLE -> closeTrackMenu()
            infoPanelRoot.visibility == View.VISIBLE -> {
                infoPanelRoot.visibility = View.GONE
                focusSoon(btnPlayPause)
            }
            popupListsRoot.visibility == View.VISIBLE -> closePopupLists()
            else -> finish()
        }
    }

    override fun onPause() {
        super.onPause()
        // Save the VOD position so «Continuer à regarder» works.
        if (!isLive && contentId.isNotEmpty()) {
            val pos = controller.positionMs()
            val dur = controller.durationMs()
            if (pos > 0) {
                lifecycleScope.launch(Dispatchers.IO) {
                    UiData.content(this@PlayerActivity).savePosition(
                        profileId, contentKind, contentId, pos, dur,
                    )
                }
            }
        }
        hideHandler.removeCallbacks(hideRunnable)
        tickerJob?.cancel()
    }

    private fun requestAudioFocus() {
        // Technique 131: full player owns audio focus; preview never does.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val request = android.media.AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN,
            )
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = request
            audioManager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
    }

    override fun onDestroy() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
        if (sleepReceiverRegistered) {
            runCatching { unregisterReceiver(sleepTimerReceiver) }
            sleepReceiverRegistered = false
        }
        PlaybackService.stop(this)
        hideHandler.removeCallbacksAndMessages(null)
        tickerJob?.cancel()
        digitJob?.cancel()
        controller.release()
        super.onDestroy()
    }

    private companion object {
        /** Menu row id for "subtitles off" — never a real engine track id. */
        const val SUB_OFF_ID = "__subtitles_off__"
    }
}

/**
 * Pure swipe-seek logic (prototype D31): a horizontal swipe past the
 * threshold seeks a fixed ±10 s; anything shorter seeks nothing.
 * Threshold is supplied in px by the caller (48dp × density).
 */
object GestureLogic {
    fun horizontalSeekSeconds(dxPx: Float, thresholdPx: Float): Long = when {
        dxPx > thresholdPx -> 10L
        dxPx < -thresholdPx -> -10L
        else -> 0L
    }
}
