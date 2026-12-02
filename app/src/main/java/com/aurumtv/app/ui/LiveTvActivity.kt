package com.aurumtv.app.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ChannelEntity
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.PackageEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live TV (prototype #live): 3 columns — Paquets / Chaînes / Aperçu.
 * Preview panel: name + description + «▶ Lire en plein écran» ONLY.
 * Focus: first package (initial); package focus loads its channels
 * (page 0, then paging on scroll); channel focus updates the preview.
 * Single click selects; double-click opens the player immediately
 * (§43). MENU / long-press on a row opens the §41 management window.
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
        findViewById<Button>(R.id.btnPreviewPlay).setOnClickListener {
            selectedChannel?.let { openChannel(it) }
        }
        findViewById<ImageView>(R.id.previewPlayIcon).setOnClickListener {
            selectedChannel?.let { openChannel(it) }
        }

        rvPackages.layoutManager = WrapLayoutManager(this)
        rvPackages.adapter = pkgAdapter
        rvPackages.setHasFixedSize(true)
        rvChannels.layoutManager = WrapLayoutManager(this)
        rvChannels.adapter = chanAdapter
        rvChannels.setHasFixedSize(true)
        // ↑ from the first channel reaches the search pill (plan §3.4).
        rvChannels.nextFocusUpId = R.id.searchPill
        findViewById<View>(R.id.searchPill).nextFocusDownId = R.id.rvChannels
        attachPaging(rvChannels) { loadNextChannelPage() }
        bindSidebarCollapseOnListEntry(rvPackages, rvChannels)

        loadPackages()
    }

    override fun onResume() {
        super.onResume()
        loadPackages()
    }

    // ------------------------------------------------------------------
    // Packages
    // ------------------------------------------------------------------

    private fun loadPackages() {
        load(
            block = {
                val store = UiData.content(this)
                val pkgs = store.mergedPackages(M3uParser.ContentKind.CHANNEL)
                val enabled = UiData.profiles(this).activeProfileIds()
                val hidden = enabled.flatMap { pid -> store.hiddenItems(pid, "PACKAGE") }
                    .map { it.contentKey }.toSet()
                Triple(pkgs, pkgs.associate { it.id to it.locked }, hidden)
            },
            onResult = { (pkgs, locked, hidden) ->
            packages = pkgs
            packageLocked = locked
            hiddenPackageIds = hidden
            showPackageRows()
            if (pkgAdapter.itemCount > 0) {
                restoreFocus("live_pkgs", rvPackages.getChildAt(0) ?: rvPackages) { id ->
                    val pos = pkgAdapter.positionOf(id)
                    if (pos >= 0) rvPackages.layoutManager?.findViewByPosition(pos) else null
                }
            }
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

    private fun onPackageFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("live_pkgs", item.stableId)
        if (item.stableId == selectedPackageId) return
        selectedPackageId = item.stableId
        val locked = packageLocked[item.stableId] == true
        if (locked && !com.aurumtv.app.settings.KidsLock.isSessionUnlocked()) {
            // Locked package: name + lock only; content stays hidden until the code.
            channels.clear()
            chanAdapter.setItems(emptyList())
            (liveEmpty as TextView).setText(R.string.locked_toast)
            liveEmpty.visibility = View.VISIBLE
            selectedChannel = null
            showPreviewEmpty()
            return
        }
        loadChannelsPage(0)
    }

    private fun onPackageClicked(item: ListRowAdapter.RowItem) {
        if (packageLocked[item.stableId] == true &&
            !com.aurumtv.app.settings.KidsLock.isSessionUnlocked()
        ) {
            ParentalGate.openIfUnlocked(this, true) { loadChannelsPage(0) }
        } else {
            loadChannelsPage(0)
        }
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
        panel.onChanged = { loadPackages() }
        panel.onToggleHidden = { show ->
            showHiddenPackages = show
            showPackageRows()
        }
        panel.show(supportFragmentManager, "mgmt")
    }

    // ------------------------------------------------------------------
    // Channels (paged — §43: never load a whole package at once)
    // ------------------------------------------------------------------

    private fun loadChannelsPage(page: Int) {
        if (channelLoading) return
        channelLoading = true
        if (page == 0) {
            channels.clear()
            chanAdapter.setItems(emptyList())
            channelEndReached = false
        }
        val pkgId = selectedPackageId
        loadChannelsJob?.cancel()
        loadChannelsJob = lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) {
                UiData.content(this@LiveTvActivity).channelsByPackage(pkgId, page)
            }
            channelLoading = false
            if (pkgId != selectedPackageId) return@launch
            if (batch.isEmpty()) {
                channelEndReached = true
            } else {
                channels += batch
                if (batch.size < ContentStore.PAGE_SIZE) channelEndReached = true
            }
            channelPage = page
            showChannelRows()
            liveEmpty.visibility = if (channels.isEmpty()) View.VISIBLE else View.GONE
            if (page == 0 && channels.isNotEmpty()) {
                val first = channels[0]
                selectedChannel = first
                showPreview(first)
                restoreFocus("live_chans", rvChannels.getChildAt(0) ?: rvChannels) { id ->
                    val pos = chanAdapter.positionOf(id)
                    if (pos >= 0) rvChannels.layoutManager?.findViewByPosition(pos) else null
                }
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
        val channel = channels.firstOrNull { it.id == item.stableId } ?: return
        selectedChannel = channel
        showPreview(channel)
    }

    private fun onChannelClicked(item: ListRowAdapter.RowItem) {
        // Single click selects (preview follows focus already); nothing else.
    }

    private fun openSelectedChannel(item: ListRowAdapter.RowItem) {
        val channel = channels.firstOrNull { it.id == item.stableId } ?: return
        openChannel(channel)
    }

    private fun openChannel(channel: ChannelEntity) {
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
        panel.onChanged = { loadChannelsPage(0) }
        panel.show(supportFragmentManager, "mgmt")
    }

    // ------------------------------------------------------------------
    // Preview
    // ------------------------------------------------------------------

    private fun showPreview(channel: ChannelEntity) {
        previewEmpty.visibility = View.GONE
        previewPanel.visibility = View.VISIBLE
        findViewById<TextView>(R.id.previewBadge).setText(R.string.live_badge)
        previewChanName.text = channel.displayNameOverride ?: channel.name
        val pkgName = packages.firstOrNull { it.id == channel.packageId }
            ?.let { it.displayNameOverride ?: it.name } ?: ""
        previewNow.text = pkgName
        previewDesc.text = ""
        previewDesc.visibility = if (pkgName.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showPreviewEmpty() {
        previewPanel.visibility = View.GONE
        previewEmpty.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------
    // Keys: MENU opens the management window for the focused row (D30).
    // ------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val focused = currentFocus
            val pkgPos = rvPackages.getChildAdapterPosition(focused ?: return super.onKeyDown(keyCode, event))
            if (pkgPos >= 0) {
                pkgAdapter.itemAt(pkgPos)?.let { openPackageMgmt(it) }
                return true
            }
            val chanPos = rvChannels.getChildAdapterPosition(focused)
            if (chanPos >= 0) {
                chanAdapter.itemAt(chanPos)?.let { openChannelMgmt(it) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
