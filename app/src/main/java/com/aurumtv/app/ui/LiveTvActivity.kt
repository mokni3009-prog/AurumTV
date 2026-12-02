package com.aurumtv.app.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ChannelEntity
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.PackageEntity
import com.aurumtv.app.player.EngineMode
import com.aurumtv.app.player.PlaybackItem
import com.aurumtv.app.player.PlayerController
import com.aurumtv.app.player.PlayerState
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live TV (prototype #live): 3 columns — Paquets / Chaînes / Aperçu.
 * Preview panel: NO central play button and no fullscreen button
 * (prototype owner correction 2026-12-02). Selecting/focusing a
 * channel auto-plays it in the preview; clicking the preview or a
 * second press on the channel opens fullscreen. MENU / long-press on a row opens the §41 management window.
 * A locked package shows name + lock and asks the code on selection
 * (kids-lock, D41). ↑ from the first channel reaches the search pill.
 * BACK: double-BACK exit (D46) — this is a root screen.
 */
class LiveTvActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.LIVE
    override val sidebarCollapsesInLists: Boolean = true
    override val exitOnBack: Boolean = true

    private lateinit var rvPackages: RecyclerView
    private lateinit var rvChannels: RecyclerView
    private lateinit var previewPanel: View
    private lateinit var previewEmpty: View
    private lateinit var liveEmpty: View
    private lateinit var previewChanName: TextView
    private lateinit var previewNow: TextView
    private lateinit var previewDesc: TextView

    private val pkgAdapter = ListRowAdapter(
        onFocus = { item, _ -> onPackageFocused(item) },
        onClick = { item, _ -> onPackageClicked(item) },
        onLongPress = { item, _ -> openPackageMgmt(item) },
        onRegisterLongPress = { view, handler -> registerLongPress(view, handler) },
    )
    private val chanAdapter = ListRowAdapter(
        onFocus = { item, _ -> onChannelFocused(item) },
        onClick = { item, _ -> onChannelClicked(item) },
        onDoubleClick = { item, _ -> openSelectedChannel(item) },
        onLongPress = { item, _ -> openChannelMgmt(item) },
        onRegisterLongPress = { view, handler -> registerLongPress(view, handler) },
    )

    private var packages: List<PackageEntity> = emptyList()
    private var packageLocked: Map<String, Boolean> = emptyMap()
    private var hiddenPackageIds: Set<String> = emptySet()
    private var showHiddenPackages = false
    private var selectedPackageId: String = ContentStore.ALL_PACKAGES_ID
    private var channels: MutableList<ChannelEntity> = mutableListOf()
    private var channelPage = 0
    private var channelLoading = false
    private var channelEndReached = false
    private var selectedChannel: ChannelEntity? = null
    private var loadChannelsJob: Job? = null
    private var previewController: PlayerController? = null
    private var previewSurfaceReady = false
    private var previewChannelId: String? = null
    private var resumePreviewChannelId: String? = null
    private var previewSurfaceView: SurfaceView? = null
    private var previewCollectorJob: Job? = null
    private var previewState: PlayerState = PlayerState.Buffering
    private var packageLoadSeq = 0
    private var contentLoadSeq = 0
    private var loadedPackageId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live_tv)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_live)
        findViewById<View>(R.id.searchPill).setOnClickListener {
            startActivity(android.content.Intent(this, SearchActivity::class.java))
            overridePendingTransition(0, 0)
        }

        rvPackages = findViewById(R.id.rvPackages)
        rvChannels = findViewById(R.id.rvChannels)
        previewPanel = findViewById(R.id.previewPanel)
        previewEmpty = findViewById(R.id.previewEmpty)
        liveEmpty = findViewById(R.id.liveEmpty)
        previewChanName = findViewById(R.id.previewChanName)
        previewNow = findViewById(R.id.previewNow)
        previewDesc = findViewById(R.id.previewDesc)
        setupPreviewSurface()
        setupResponsiveColumns()
        // No play button in the preview: tapping the preview itself
        // opens fullscreen (prototype behaviour).
        val previewClick = View.OnClickListener {
            val channel = selectedChannel
            if (channel != null) openChannel(channel)
            else reportUiAnomaly("preview-tap-no-selection")
        }
        previewPanel.setOnClickListener(previewClick)
        findViewById<View>(R.id.previewBox).setOnClickListener(previewClick)

        rvPackages.layoutManager = WrapLayoutManager(this)
        rvPackages.adapter = pkgAdapter
        rvPackages.setHasFixedSize(true)
        rvChannels.layoutManager = WrapLayoutManager(this)
        rvChannels.adapter = chanAdapter
        rvChannels.setHasFixedSize(true)
        // ↑ from the first channel reaches the search pill (plan §3.4).
        rvChannels.nextFocusUpId = R.id.searchPill
        // Remote ArrowRight from channels focuses the preview
        // (prototype); OK/tap on preview opens fullscreen.
        rvChannels.nextFocusRightId = R.id.previewBox
        findViewById<View>(R.id.previewBox).nextFocusLeftId = R.id.rvChannels
        findViewById<View>(R.id.searchPill).nextFocusDownId = R.id.rvChannels
        attachPaging(rvChannels) { loadNextChannelPage() }
        bindSidebarCollapseOnListEntry(rvPackages, rvChannels)
        registerHighlightOwner(pkgAdapter)
        registerHighlightOwner(chanAdapter)

        loadPackages()
    }

    override fun onStart() {
        super.onStart()
        ensurePreviewController()
        // Restart only a preview that was playing before stop.
        val resumeId = resumePreviewChannelId
        if (resumeId != null) {
            channels.firstOrNull { it.id == resumeId }?.let { startPreview(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        loadPackages()
        if (intent?.getBooleanExtra("dev_capture_popups", false) == true &&
            !devPopupTourDone
        ) {
            devPopupTourDone = true
            intent.removeExtra("dev_capture_popups")
            window.decorView.postDelayed({ runDevPopupTour() }, 1_200L)
        }
    }

    private var devPopupTourDone = false

    /**
     * Dev capture tour popups: open, capture, close each popup type
     * without selecting anything — no data/settings change, no
     * destructive confirmation. Management panel (first channel, if
     * any) then parental PIN pad (cancelled, nothing entered).
     */
    private fun runDevPopupTour() {
        val channel = selectedChannel ?: channels.firstOrNull()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var delay = 0L
        if (channel != null) {
            val panel = ManagementPanel.forItem(
                profileId = channel.profileId,
                packageId = channel.packageId,
                contentKey = channel.id,
                name = channel.displayNameOverride ?: channel.name,
                kind = M3uParser.ContentKind.CHANNEL,
                isFavorite = channel.isFavorite,
                showHidden = false,
            )
            panel.show(supportFragmentManager, "dev-mgmt-capture")
            delay += 900L
            handler.postDelayed({
                com.aurumtv.app.report.UiCaptureTour
                    .capturePopup(this, "popup-management")
            }, delay)
            delay += 600L
            handler.postDelayed({ panel.dismissAllowingStateLoss() }, delay)
        }
        delay += 600L
        handler.postDelayed({
            val pin = com.aurumtv.app.settings.PinPadDialog.newInstance(
                com.aurumtv.app.settings.PinPadDialog.Mode.UNLOCK,
                R.string.pin_title_unlock,
            )
            pin.show(supportFragmentManager, "dev-pin-capture")
            handler.postDelayed({
                com.aurumtv.app.report.UiCaptureTour
                    .capturePopup(this, "popup-parental-pin")
                handler.postDelayed({ pin.dismissAllowingStateLoss() }, 600L)
            }, 900L)
        }, delay)
        // Remaining popup types, each opened empty/no-op and closed
        // without confirming anything.
        val extraPopups: List<Pair<String, () -> androidx.fragment.app.DialogFragment>> =
            listOf(
                "popup-add-list-sheet" to { AddListSheet.newAdd() },
                "popup-confirm" to {
                    ConfirmDialog.newInstance(
                        titleRes = R.string.quit_title,
                        messageRes = R.string.quit_msg,
                        okRes = R.string.btn_quit,
                        onOk = {},
                    )
                },
                "popup-text-input" to {
                    TextInputDialog.newInstance(
                        titleRes = R.string.m_new_pkg,
                        hintRes = R.string.create_hint,
                        okRes = R.string.btn_create_pkg,
                        initialText = "",
                    ) {}
                },
            )
        var extraDelay = delay + 2_100L
        for ((popupId, factory) in extraPopups) {
            handler.postDelayed({
                val dialog = factory()
                dialog.show(supportFragmentManager, "dev-$popupId")
                handler.postDelayed({
                    com.aurumtv.app.report.UiCaptureTour
                        .capturePopup(this, popupId)
                    handler.postDelayed(
                        { dialog.dismissAllowingStateLoss() }, 600L,
                    )
                }, 900L)
            }, extraDelay)
            extraDelay += 2_100L
        }
    }

    override fun onStop() {
        releasePreview()
        super.onStop()
    }

    /**
     * Prototype column behaviour: packages clamp(148, 15vw, 250),
     * channels clamp(208, 21vw, 350), preview takes all remaining
     * width. Computed from the actual window width on every layout —
     * never fixed dp copied from a nominal prototype size.
     */
    private fun setupResponsiveColumns() {
        val root = findViewById<View>(R.id.liveRoot)
        val pkgColumn = findViewById<View>(R.id.pkgColumn)
        val chanColumn = findViewById<View>(R.id.chanColumn)
        fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
        fun apply() {
            if (root.width <= 0) return
            val pkgWidth = (root.width * 0.15f).toInt().coerceIn(dp(148), dp(250))
            val chanWidth = (root.width * 0.21f).toInt().coerceIn(dp(208), dp(350))
            if (pkgColumn.layoutParams.width != pkgWidth) {
                pkgColumn.layoutParams = pkgColumn.layoutParams.apply { width = pkgWidth }
            }
            if (chanColumn.layoutParams.width != chanWidth) {
                chanColumn.layoutParams = chanColumn.layoutParams.apply { width = chanWidth }
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> apply() }
        root.post { apply() }
    }

    private fun setupPreviewSurface() {
        val container = findViewById<android.widget.FrameLayout>(R.id.previewSurfaceContainer)
        val surfaceView = SurfaceView(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
            isFocusable = false
            isClickable = false
        }
        previewSurfaceView = surfaceView
        container.addView(surfaceView)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                previewSurfaceReady = true
                ensurePreviewController()
                previewController?.attachSurface(holder.surface)
                val resumeId = resumePreviewChannelId
                if (resumeId != null) {
                    channels.firstOrNull { it.id == resumeId }
                        ?.let { startPreview(it) }
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                previewSurfaceReady = false
                previewController?.detachSurface(holder.surface)
            }
        })
    }

    private var previewEngineMode: EngineMode = EngineMode.MPV

    private fun ensurePreviewController() {
        val mode = EngineMode.fromSetting(UiData.settings(this).engineMode)
        val existing = previewController
        if (existing != null) {
            if (previewEngineMode != mode) {
                previewEngineMode = mode
                existing.setEngine(mode)
                // Force same-channel preview replay on newly selected engine.
                previewChannelId = null
            }
            return
        }
        previewEngineMode = mode
        val controller = PlayerController(this, previewMode = true)
        controller.setEngine(mode)
        // Preview is picture-only; full player owns audible playback.
        controller.setVolumePercent(0)
        previewController = controller
        previewSurfaceView?.holder?.surface
            ?.takeIf { it.isValid }
            ?.let { controller.attachSurface(it) }
        previewCollectorJob?.cancel()
        previewCollectorJob = lifecycleScope.launch {
            controller.state().collect { state ->
                if (previewController !== controller) return@collect
                previewState = state
                findViewById<View>(R.id.previewStatus).visibility =
                    if (state is PlayerState.Playing) View.VISIBLE else View.GONE
                // Preview failure visibility is the controller's
                // engine-failure/giveup report (preview=true). A
                // second UI-defect report here only duplicated a
                // dead-source giveup as a UI fault.
            }
        }
    }

    private fun startPreview(channel: ChannelEntity, force: Boolean = false) {
        if (!previewSurfaceReady) return
        ensurePreviewController()
        if (!force && previewChannelId == channel.id &&
            (previewState is PlayerState.Playing || previewState is PlayerState.Buffering)
        ) {
            return
        }
        previewChannelId = channel.id
        previewState = PlayerState.Buffering
        findViewById<View>(R.id.previewStatus).visibility = View.GONE
        lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) {
                runCatching {
                    UiData.db(this@LiveTvActivity).profileDao()
                        .byId(channel.profileId)
                }.getOrNull()
            }
            if (previewChannelId != channel.id) return@launch
            previewController?.play(
                PlaybackItem(
                    url = com.aurumtv.app.data.PlaylistOptions.applyFormat(
                        channel.url, profile?.streamFormat,
                    ),
                    title = channel.displayNameOverride ?: channel.name,
                    isLive = true,
                    userAgent = profile?.userAgent,
                ),
            )
        }
    }

    private fun releasePreview(keepResume: Boolean = true) {
        if (keepResume && previewChannelId != null) {
            resumePreviewChannelId = previewChannelId
        }
        if (!keepResume) resumePreviewChannelId = null
        previewCollectorJob?.cancel()
        previewCollectorJob = null
        previewController?.release()
        previewController = null
        previewChannelId = null
        previewState = PlayerState.Buffering
    }

    // ------------------------------------------------------------------
    // Packages
    // ------------------------------------------------------------------

    private fun loadPackages(forceContent: Boolean = false) {
        val seq = ++packageLoadSeq
        load(
            area = "live-tv", operation = "load-packages",
            block = {
                val store = UiData.content(this)
                val pkgs = store.mergedPackages(M3uParser.ContentKind.CHANNEL)
                val enabled = UiData.profiles(this).activeProfileIds()
                val hidden = enabled.flatMap { pid -> store.hiddenItems(pid, "PACKAGE") }
                    .map { it.contentKey }.toSet()
                Triple(pkgs, pkgs.associate { it.id to it.locked }, hidden)
            },
            onResult = { (pkgs, locked, hidden) ->
                if (seq != packageLoadSeq) return@load
                packages = pkgs
                packageLocked = locked
                hiddenPackageIds = hidden
                val visibleIds = pkgs
                    .filter { !hidden.contains(it.id) || showHiddenPackages }
                    .map { it.id }.toSet()
                if (selectedPackageId != ContentStore.ALL_PACKAGES_ID &&
                    selectedPackageId !in visibleIds
                ) {
                    selectedPackageId = ContentStore.ALL_PACKAGES_ID
                    loadedPackageId = null
                }
                showPackageRows()
                // Explicit initial load: never depend on focus landing
                // in the list (owner empty-list defect 2026-12-02).
                ensureSelectedContent(forceContent)
                if (pkgAdapter.itemCount > 0) {
                    restoreFocus("live_pkgs", rvPackages.getChildAt(0) ?: rvPackages) { id ->
                        val pos = pkgAdapter.positionOf(id)
                        if (pos >= 0) rvPackages.layoutManager?.findViewByPosition(pos) else null
                    }
                }
            },
            onError = {
                (liveEmpty as TextView).setText(R.string.loading_error)
                liveEmpty.visibility = View.VISIBLE
            },
        )
    }

    private fun showPackageRows() {
        val visible = packages.filter { !hiddenPackageIds.contains(it.id) || showHiddenPackages }
        val rows = mutableListOf<ListRowAdapter.RowItem>()
        rows += ListRowAdapter.RowItem(ContentStore.ALL_PACKAGES_ID, getString(R.string.all_channels))
        rows += visible.map {
            ListRowAdapter.RowItem(
                stableId = it.id,
                name = it.displayNameOverride ?: it.name,
                isLocked = it.locked,
                dimmed = hiddenPackageIds.contains(it.id),
            )
        }
        pkgAdapter.setItems(rows)
    }

    private fun ensureSelectedContent(force: Boolean = false) {
        if (isSelectedLocked()) {
            showLockedPackage()
            return
        }
        if (force || loadedPackageId != selectedPackageId) {
            loadChannelsPage(0, force = true)
        }
    }

    private fun isSelectedLocked(): Boolean =
        packageLocked[selectedPackageId] == true &&
            !com.aurumtv.app.settings.KidsLock.isSessionUnlocked()

    private fun showLockedPackage() {
        contentLoadSeq++
        loadChannelsJob?.cancel()
        channelLoading = false
        loadedPackageId = null
        channels.clear()
        chanAdapter.setItems(emptyList())
        (liveEmpty as TextView).setText(R.string.locked_toast)
        liveEmpty.visibility = View.VISIBLE
        selectedChannel = null
        showPreviewEmpty()
    }

    private fun selectPackage(item: ListRowAdapter.RowItem, openLocked: Boolean) {
        val changed = item.stableId != selectedPackageId
        selectedPackageId = item.stableId
        if (isSelectedLocked()) {
            showLockedPackage()
            if (openLocked) {
                ParentalGate.openIfUnlocked(this, true) {
                    loadedPackageId = null
                    ensureSelectedContent(force = true)
                }
            }
            return
        }
        if (changed || loadedPackageId != selectedPackageId) {
            releasePreview(keepResume = false)
            selectedChannel = null
            loadChannelsPage(0, force = true)
        }
    }

    private fun onPackageFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("live_pkgs", item.stableId)
        selectPackage(item, openLocked = false)
    }

    private fun onPackageClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("live_pkgs", item.stableId)
        selectPackage(item, openLocked = true)
    }

    private fun openPackageMgmt(item: ListRowAdapter.RowItem) {
        if (item.stableId == ContentStore.ALL_PACKAGES_ID) return
        val pkg = packages.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forPackage(
            profileId = pkg.profileId,
            packageId = pkg.id,
            name = pkg.displayNameOverride ?: pkg.name,
            kind = M3uParser.ContentKind.CHANNEL,
            locked = pkg.locked,
            showHidden = showHiddenPackages,
        )
        panel.onChanged = { loadPackages(forceContent = true) }
        panel.onToggleHidden = { show ->
            showHiddenPackages = show
            showPackageRows()
        }
        panel.show(supportFragmentManager, "mgmt")
    }

    // ------------------------------------------------------------------
    // Channels (paged — §43: never load a whole package at once)
    // ------------------------------------------------------------------

    private fun loadChannelsPage(page: Int, force: Boolean = false) {
        if (page > 0 && (channelLoading || channelEndReached)) return
        if (page == 0 && isSelectedLocked()) {
            showLockedPackage()
            return
        }
        val seq = ++contentLoadSeq
        val pkgId = selectedPackageId
        channelLoading = true
        if (page == 0) {
            channels.clear()
            chanAdapter.setItems(emptyList())
            channelEndReached = false
            channelPage = 0
            (liveEmpty as TextView).setText(R.string.no_chan)
            liveEmpty.visibility = View.GONE
        }
        loadChannelsJob?.cancel()
        loadChannelsJob = lifecycleScope.launch {
            try {
                val (batch, totalCount) = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@LiveTvActivity)
                    val rows = store.channelsByPackage(pkgId, page)
                    val total = if (page == 0 && rows.isEmpty()) {
                        store.countChannelsByPackage(pkgId)
                    } else {
                        -1
                    }
                    rows to total
                }
                if (seq != contentLoadSeq || pkgId != selectedPackageId) return@launch
                channelLoading = false
                if (batch.isEmpty()) {
                    channelEndReached = true
                } else {
                    channels += batch
                    if (batch.size < ContentStore.PAGE_SIZE) channelEndReached = true
                }
                channelPage = page
                if (page == 0) loadedPackageId = pkgId
                showChannelRows()
                liveEmpty.visibility = if (channels.isEmpty()) View.VISIBLE else View.GONE
                if (page == 0 && channels.isEmpty() && packages.isNotEmpty()) {
                    ErrorReporter.reportTechnical(
                        this@LiveTvActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                        "live-tv", "empty-content-page",
                        mapOf(
                            "kind" to "CHANNEL",
                            "packageCount" to packages.size.toString(),
                            "totalCount" to totalCount.toString(),
                            "allPackages" to (pkgId == ContentStore.ALL_PACKAGES_ID).toString(),
                        ),
                    )
                }
                if (page == 0 && channels.isNotEmpty()) {
                    val first = channels[0]
                    selectedChannel = first
                    showPreview(first, play = true)
                    val currentFocus = currentFocus
                    if (currentFocus == null ||
                        (currentFocus !== rvPackages &&
                            !isDescendantForFocus(currentFocus, rvPackages))
                    ) {
                        restoreFocus("live_chans", rvChannels.getChildAt(0) ?: rvChannels) { id ->
                            val pos = chanAdapter.positionOf(id)
                            if (pos >= 0) rvChannels.layoutManager?.findViewByPosition(pos) else null
                        }
                    }
                } else if (page == 0) {
                    selectedChannel = null
                    showPreviewEmpty()
                }
                validateContentDisplay(
                    screen = "live-tv", kind = "CHANNEL",
                    packageCount = packages.size,
                    contentCount = channels.size,
                    adapterCount = chanAdapter.itemCount,
                    emptyVisible = liveEmpty.visibility == View.VISIBLE,
                    detailVisible = channels.isEmpty() ||
                        previewPanel.visibility == View.VISIBLE,
                    selectedPresent = channels.isEmpty() || selectedChannel != null,
                    page = page,
                    wrongPackageCount = if (pkgId == ContentStore.ALL_PACKAGES_ID) {
                        channels.count { ch -> packages.none { it.id == ch.packageId } }
                    } else {
                        channels.count { it.packageId != pkgId }
                    },
                )
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != contentLoadSeq) return@launch
                channelLoading = false
                loadedPackageId = null
                ErrorReporter.reportThrowable(
                    this@LiveTvActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "live-tv", "load-channels-page-$page", throwable,
                    mapOf("kind" to "CHANNEL", "packageCount" to packages.size.toString()),
                )
                (liveEmpty as TextView).setText(R.string.loading_error)
                liveEmpty.visibility = View.VISIBLE
                showPreviewEmpty()
            }
        }
    }

    private fun loadNextChannelPage() {
        if (!channelLoading && !channelEndReached) loadChannelsPage(channelPage + 1)
    }

    private fun showChannelRows() {
        chanAdapter.setItems(
            channels.map {
                ListRowAdapter.RowItem(
                    stableId = it.id,
                    name = it.displayNameOverride ?: it.name,
                    isFavorite = it.isFavorite,
                    showStar = it.isFavorite,
                )
            },
        )
    }

    private fun onChannelFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("live_chans", item.stableId)
        val channel = channels.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("channel-focus-missing-row")
            return
        }
        selectedChannel = channel
        // Selection auto-plays in the preview (owner correction).
        showPreview(channel, play = true)
    }

    private fun onChannelClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("live_chans", item.stableId)
        val channel = channels.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("channel-click-missing-row")
            return
        }
        selectedChannel = channel
        // First tap/OK on a channel plays it in the preview window;
        // the adapter's second consecutive tap opens fullscreen.
        showPreview(channel, play = true)
    }

    private fun openSelectedChannel(item: ListRowAdapter.RowItem) {
        val channel = channels.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("channel-open-missing-row")
            return
        }
        openChannel(channel)
    }

    private fun openChannel(channel: ChannelEntity) {
        // Never run preview + full player on the same source at once.
        releasePreview()
        write {
            UiData.content(this).savePosition(
                channel.profileId, M3uParser.ContentKind.CHANNEL.name, channel.id, 0L, 0L,
            )
        }
        openPlayer(
            url = channel.url,
            title = channel.displayNameOverride ?: channel.name,
            isLive = true,
            contentKind = M3uParser.ContentKind.CHANNEL.name,
            contentId = channel.id,
            profileId = channel.profileId,
        )
    }

    private fun openChannelMgmt(item: ListRowAdapter.RowItem) {
        val channel = channels.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forItem(
            profileId = channel.profileId,
            packageId = channel.packageId,
            contentKey = channel.id,
            name = channel.displayNameOverride ?: channel.name,
            kind = M3uParser.ContentKind.CHANNEL,
            isFavorite = channel.isFavorite,
            showHidden = false,
        )
        panel.onChanged = { loadPackages(forceContent = true) }
        panel.show(supportFragmentManager, "mgmt")
    }

    // ------------------------------------------------------------------
    // Preview
    // ------------------------------------------------------------------

    private fun showPreview(channel: ChannelEntity, play: Boolean = false) {
        previewEmpty.visibility = View.GONE
        previewPanel.visibility = View.VISIBLE
        findViewById<TextView>(R.id.previewBadge).setText(R.string.live_badge)
        previewChanName.text = channel.displayNameOverride ?: channel.name
        val pkgName = packages.firstOrNull { it.id == channel.packageId }
            ?.let { it.displayNameOverride ?: it.name } ?: ""
        previewNow.text = pkgName
        previewDesc.text = ""
        previewDesc.visibility = if (pkgName.isEmpty()) View.GONE else View.VISIBLE
        if (play) startPreview(channel)
    }

    private fun isDescendantForFocus(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun showPreviewEmpty() {
        releasePreview(keepResume = false)
        previewPanel.visibility = View.GONE
        previewEmpty.visibility = View.VISIBLE
    }


}
