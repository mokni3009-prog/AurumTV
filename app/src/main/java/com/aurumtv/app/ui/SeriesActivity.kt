package com.aurumtv.app.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.EpisodeEntity
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.PackageEntity
import com.aurumtv.app.data.SeriesEntity
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Séries (prototype #series): packages / series names / detail panel
 * + seasons + episode menu. The detail panel follows focus; «▶»
 * plays the first episode of the selected season, «🎞 Épisodes»
 * opens the episode menu (prototype .ep-item list). Double-click a
 * name opens the player immediately (§43). MENU / long-press opens
 * the §41 management window. BACK: double-BACK exit (D46).
 */
class SeriesActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.SERIES
    override val sidebarCollapsesInLists: Boolean = true
    override val exitOnBack: Boolean = true

    private lateinit var rvPackages: RecyclerView
    private lateinit var rvItems: RecyclerView
    private lateinit var detailPanel: View
    private lateinit var detailArt: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailDesc: TextView
    private lateinit var btnDetailPlay: Button
    private lateinit var btnEpisodes: Button
    private lateinit var btnDetailFav: Button
    private lateinit var seasonSeg: LinearLayout
    private lateinit var seriesEmpty: View
    private lateinit var epMenuRoot: View
    private lateinit var rvEpisodes: RecyclerView

    private val pkgAdapter = ListRowAdapter(
        onFocus = { item, _ -> onPackageFocused(item) },
        onClick = { item, _ -> onPackageClicked(item) },
        onLongPress = { item, _ -> openPackageMgmt(item) },
        onRegisterLongPress = { view, handler -> registerLongPress(view, handler) },
    )
    private val itemAdapter = ListRowAdapter(
        onFocus = { item, _ -> onItemFocused(item) },
        onClick = { item, _ -> onItemClicked(item) },
        onDoubleClick = { item, _ -> openSelectedItem(item) },
        onLongPress = { item, _ -> openItemMgmt(item) },
        onRegisterLongPress = { view, handler -> registerLongPress(view, handler) },
    )
    private val episodeAdapter = EpisodeAdapter(
        menu = true,
        onClick = { item, _ -> onEpisodeClicked(item) },
    )

    private var packages: List<PackageEntity> = emptyList()
    private var selectedPackageId: String = ContentStore.ALL_PACKAGES_ID
    private var items: MutableList<SeriesEntity> = mutableListOf()
    private var itemPage = 0
    private var itemLoading = false
    private var itemEndReached = false
    private var selectedItem: SeriesEntity? = null
    private var episodesBySeason: Map<Int, List<EpisodeEntity>> = emptyMap()
    private var selectedSeason: Int = 1
    private var loadJob: Job? = null
    private var packageLocked: Map<String, Boolean> = emptyMap()
    private var packageLoadSeq = 0
    private var contentLoadSeq = 0
    private var loadedPackageId: String? = null
    private var episodeLoadSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_series)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_series)
        findViewById<View>(R.id.searchPill).setOnClickListener {
            startActivity(android.content.Intent(this, SearchActivity::class.java))
            overridePendingTransition(0, 0)
        }
        rvPackages = findViewById(R.id.rvPackages)
        rvItems = findViewById(R.id.rvItems)
        detailPanel = findViewById(R.id.detailPanel)
        detailArt = findViewById(R.id.detailArt)
        detailTitle = findViewById(R.id.detailTitle)
        detailMeta = findViewById(R.id.detailMeta)
        detailDesc = findViewById(R.id.detailDesc)
        btnDetailPlay = findViewById(R.id.btnDetailPlay)
        btnEpisodes = findViewById(R.id.btnEpisodes)
        btnDetailFav = findViewById(R.id.btnDetailFav)
        seasonSeg = findViewById(R.id.seasonSeg)
        seriesEmpty = findViewById(R.id.seriesEmpty)
        epMenuRoot = findViewById(R.id.epMenuRoot)
        rvEpisodes = findViewById(R.id.rvEpisodes)
        // Episode menu: prototype .ep-menu max-height 264px, internal
        // scrolling; width capped by vw so it never clips sideways.
        FirstScreenResponsive.bindOverlayPanel(
            window.decorView, findViewById(R.id.epMenuPanel), 520f, 0.94f, 0.88f, 264f,
        )
        btnDetailPlay.setOnClickListener { playFirstEpisodeOfSeason() }
        btnEpisodes.setOnClickListener { toggleEpisodeMenu() }
        btnDetailFav.setOnClickListener { selectedItem?.let { toggleFav(it) } }

        rvPackages.layoutManager = WrapLayoutManager(this)
        rvPackages.adapter = pkgAdapter
        rvItems.layoutManager = WrapLayoutManager(this)
        rvItems.adapter = itemAdapter
        rvEpisodes.layoutManager = LinearLayoutManager(this)
        rvEpisodes.adapter = episodeAdapter
        attachPaging(rvItems) { loadNextPage() }
        bindSidebarCollapseOnListEntry(rvPackages, rvItems, rvEpisodes)
        registerHighlightOwner(pkgAdapter)
        registerHighlightOwner(itemAdapter)
        registerHighlightOwner(episodeAdapter)
        loadPackages()
    }

    override fun onResume() {
        super.onResume()
        loadPackages()
    }

    private fun loadPackages(forceContent: Boolean = false) {
        val seq = ++packageLoadSeq
        load(
            area = "series", operation = "load-packages",
            block = {
                UiData.content(this).mergedPackages(M3uParser.ContentKind.SERIES)
            },
            onResult = { pkgs ->
                if (seq != packageLoadSeq) return@load
                packages = pkgs
                packageLocked = pkgs.associate { it.id to it.locked }
                if (selectedPackageId != ContentStore.ALL_PACKAGES_ID &&
                    pkgs.none { it.id == selectedPackageId }
                ) {
                    selectedPackageId = ContentStore.ALL_PACKAGES_ID
                    loadedPackageId = null
                }
                pkgAdapter.setItems(
                    listOf(ListRowAdapter.RowItem(ContentStore.ALL_PACKAGES_ID, getString(R.string.all_series))) +
                        pkgs.map {
                            ListRowAdapter.RowItem(it.id, it.displayNameOverride ?: it.name, isLocked = it.locked)
                        },
                )
                ensureSelectedContent(forceContent)
                if (pkgAdapter.itemCount > 0) {
                    restoreFocus("series_pkgs", rvPackages.getChildAt(0) ?: rvPackages) { id ->
                        val pos = pkgAdapter.positionOf(id)
                        if (pos >= 0) rvPackages.layoutManager?.findViewByPosition(pos) else null
                    }
                }
            },
            onError = {
                (seriesEmpty as TextView).setText(R.string.loading_error)
                seriesEmpty.visibility = View.VISIBLE
                detailPanel.visibility = View.GONE
            },
        )
    }

    private fun ensureSelectedContent(force: Boolean = false) {
        if (isSelectedLocked()) {
            showLockedPackage()
            return
        }
        if (force || loadedPackageId != selectedPackageId) loadPage(0, force = true)
    }

    private fun isSelectedLocked(): Boolean =
        packageLocked[selectedPackageId] == true &&
            !com.aurumtv.app.settings.KidsLock.isSessionUnlocked()

    private fun showLockedPackage() {
        contentLoadSeq++
        episodeLoadSeq++
        loadJob?.cancel()
        itemLoading = false
        loadedPackageId = null
        items.clear()
        itemAdapter.setItems(emptyList())
        selectedItem = null
        episodesBySeason = emptyMap()
        episodeAdapter.setItems(emptyList())
        epMenuRoot.visibility = View.GONE
        detailPanel.visibility = View.GONE
        (seriesEmpty as TextView).setText(R.string.locked_toast)
        seriesEmpty.visibility = View.VISIBLE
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
        if (changed || loadedPackageId != selectedPackageId) loadPage(0, force = true)
    }

    private fun onPackageFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("series_pkgs", item.stableId)
        selectPackage(item, openLocked = false)
    }

    private fun onPackageClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("series_pkgs", item.stableId)
        selectPackage(item, openLocked = true)
    }

    private fun openPackageMgmt(item: ListRowAdapter.RowItem) {
        if (item.stableId == ContentStore.ALL_PACKAGES_ID) return
        val pkg = packages.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forPackage(
            pkg.profileId, pkg.id, pkg.displayNameOverride ?: pkg.name,
            M3uParser.ContentKind.SERIES, pkg.locked, false,
        )
        panel.onChanged = { loadPackages(forceContent = true) }
        panel.show(supportFragmentManager, "mgmt")
    }

    private fun loadPage(page: Int, force: Boolean = false) {
        if (page > 0 && (itemLoading || itemEndReached)) return
        if (page == 0 && isSelectedLocked()) {
            showLockedPackage()
            return
        }
        val seq = ++contentLoadSeq
        val pkgId = selectedPackageId
        itemLoading = true
        if (page == 0) {
            items.clear()
            itemAdapter.setItems(emptyList())
            itemEndReached = false
            itemPage = 0
            (seriesEmpty as TextView).setText(R.string.no_serie_pkg)
            seriesEmpty.visibility = View.GONE
        }
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            try {
                val (batch, totalCount) = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@SeriesActivity)
                    val rows = store.seriesByPackage(pkgId, page)
                    val total = if (page == 0 && rows.isEmpty()) {
                        store.countSeriesByPackage(pkgId)
                    } else {
                        -1
                    }
                    rows to total
                }
                if (seq != contentLoadSeq || pkgId != selectedPackageId) return@launch
                itemLoading = false
                if (batch.isEmpty()) itemEndReached = true
                else {
                    items += batch
                    if (batch.size < ContentStore.PAGE_SIZE) itemEndReached = true
                }
                itemPage = page
                if (page == 0) loadedPackageId = pkgId
                showItemRows()
                seriesEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                if (page == 0 && items.isEmpty() && packages.isNotEmpty()) {
                    ErrorReporter.reportTechnical(
                        this@SeriesActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                        "series", "empty-content-page",
                        mapOf(
                            "kind" to "SERIES",
                            "packageCount" to packages.size.toString(),
                            "totalCount" to totalCount.toString(),
                            "allPackages" to (pkgId == ContentStore.ALL_PACKAGES_ID).toString(),
                        ),
                    )
                }
                if (page == 0 && items.isNotEmpty()) {
                    selectedItem = items[0]
                    showDetail(items[0])
                } else if (page == 0) {
                    selectedItem = null
                    detailPanel.visibility = View.GONE
                }
                validateContentDisplay(
                    screen = "series", kind = "SERIES",
                    packageCount = packages.size,
                    contentCount = items.size,
                    adapterCount = itemAdapter.itemCount,
                    emptyVisible = seriesEmpty.visibility == View.VISIBLE,
                    detailVisible = items.isEmpty() ||
                        detailPanel.visibility == View.VISIBLE,
                    selectedPresent = items.isEmpty() || selectedItem != null,
                    page = page,
                    wrongPackageCount = if (pkgId == ContentStore.ALL_PACKAGES_ID) {
                        items.count { series -> packages.none { it.id == series.packageId } }
                    } else {
                        items.count { it.packageId != pkgId }
                    },
                )
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != contentLoadSeq) return@launch
                itemLoading = false
                loadedPackageId = null
                ErrorReporter.reportThrowable(
                    this@SeriesActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "series", "load-series-page-$page", throwable,
                    mapOf("kind" to "SERIES", "packageCount" to packages.size.toString()),
                )
                (seriesEmpty as TextView).setText(R.string.loading_error)
                seriesEmpty.visibility = View.VISIBLE
                detailPanel.visibility = View.GONE
            }
        }
    }

    private fun showItemRows() {
        itemAdapter.setItems(
            items.map {
                ListRowAdapter.RowItem(
                    it.id, it.displayNameOverride ?: it.title,
                    isFavorite = it.isFavorite, showStar = it.isFavorite,
                )
            },
        )
    }

    private fun loadNextPage() {
        if (!itemLoading && !itemEndReached) loadPage(itemPage + 1)
    }

    private fun onItemFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("series_items", item.stableId)
        val series = items.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("series-focus-missing-row")
            return
        }
        selectedItem = series
        showDetail(series)
    }

    private fun onItemClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("series_items", item.stableId)
        val series = items.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("series-click-missing-row")
            return
        }
        selectedItem = series
        showDetail(series)
    }

    private fun showDetail(series: SeriesEntity) {
        detailPanel.visibility = View.VISIBLE
        detailArt.load(series.posterUrl) {
            placeholder(R.drawable.bg_art)
            error(R.drawable.bg_art)
            listener(onError = { _, result ->
                reportPosterError("series", "SERIES", result.throwable.javaClass.simpleName)
            })
        }
        detailTitle.text = series.displayNameOverride ?: series.title
        val meta = listOfNotNull(series.year?.toString(), series.rating).joinToString(" · ")
        detailMeta.text = meta
        detailMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        detailDesc.text = series.description ?: ""
        detailDesc.visibility = if (series.description.isNullOrBlank()) View.GONE else View.VISIBLE
        btnDetailFav.setText(if (series.isFavorite) R.string.in_favs else R.string.add_fav)
        epMenuRoot.visibility = View.GONE
        loadEpisodes(series)
    }

    /** Episodes load on IO (up to MAX_EPISODES_PER_SERIES) and group by season. */
    private fun loadEpisodes(series: SeriesEntity) {
        val seq = ++episodeLoadSeq
        lifecycleScope.launch {
            try {
                val episodes = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@SeriesActivity)
                    val all = mutableListOf<EpisodeEntity>()
                    var page = 0
                    while (all.size < ContentStore.MAX_EPISODES_PER_SERIES) {
                        val batch = store.episodesOf(series.id, page)
                        if (batch.isEmpty()) break
                        all += batch
                        if (batch.size < ContentStore.PAGE_SIZE) break
                        page++
                    }
                    all
                }
                if (seq != episodeLoadSeq || selectedItem?.id != series.id) return@launch
                episodesBySeason = episodes.groupBy { it.season ?: 1 }.toSortedMap()
                selectedSeason = episodesBySeason.keys.firstOrNull() ?: 1
                if (episodes.isEmpty()) {
                    ErrorReporter.reportTechnical(
                        this@SeriesActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                        "series", "empty-episodes",
                        mapOf("kind" to "SERIES", "episodeCount" to "0"),
                    )
                }
                showSeasonSeg()
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != episodeLoadSeq) return@launch
                ErrorReporter.reportThrowable(
                    this@SeriesActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "series", "load-episodes", throwable,
                    mapOf("kind" to "SERIES"),
                )
                episodesBySeason = emptyMap()
                showSeasonSeg()
            }
        }
    }

    private fun showSeasonSeg() {
        seasonSeg.removeAllViews()
        for (season in episodesBySeason.keys) {
            val btn = Button(this, null, 0, R.style.Aurum_Button_Seg).apply {
                text = "${getString(R.string.season)} $season"
                isFocusable = true
                setBackgroundResource(
                    if (season == selectedSeason) R.drawable.bg_seg_on else R.drawable.bg_seg,
                )
                setOnClickListener {
                    selectedSeason = season
                    showSeasonSeg()
                    showEpisodeMenu()
                }
            }
            seasonSeg.addView(btn)
        }
        seasonSeg.visibility = if (episodesBySeason.size > 1) View.VISIBLE else View.GONE
    }

    private fun toggleEpisodeMenu() {
        if (epMenuRoot.visibility == View.VISIBLE) {
            epMenuRoot.visibility = View.GONE
        } else {
            showEpisodeMenu()
        }
    }

    private fun showEpisodeMenu() {
        val episodes = episodesBySeason[selectedSeason].orEmpty()
        episodeAdapter.setItems(
            episodes.mapIndexed { index, ep ->
                EpisodeAdapter.EpisodeItem(
                    stableId = ep.id,
                    numberText = (ep.episode ?: (index + 1)).toString(),
                    name = ep.title,
                    duration = ep.durationSecs?.let { "${it / 60} min" } ?: "",
                )
            },
        )
        epMenuRoot.visibility = View.VISIBLE
        rvEpisodes.post { rvEpisodes.getChildAt(0)?.requestFocus() }
    }

    private fun onEpisodeClicked(item: EpisodeAdapter.EpisodeItem) {
        val episode = episodesBySeason[selectedSeason]?.firstOrNull { it.id == item.stableId } ?: return
        openEpisode(episode)
    }

    private fun playFirstEpisodeOfSeason() {
        val episode = episodesBySeason[selectedSeason]?.firstOrNull() ?: return
        openEpisode(episode)
    }

    private fun openEpisode(episode: EpisodeEntity) {
        val series = selectedItem ?: return
        openPlayer(
            url = episode.url,
            title = "${series.displayNameOverride ?: series.title} — ${episode.title}",
            isLive = false,
            contentKind = M3uParser.ContentKind.SERIES.name,
            contentId = series.id,
            profileId = series.profileId,
            season = episode.season ?: 1,
            episodeIndex = episode.episode ?: 0,
            positionMs = episode.resumePositionMs,
        )
    }

    private fun openSelectedItem(item: ListRowAdapter.RowItem) {
        val series = items.firstOrNull { it.id == item.stableId } ?: return
        // Double-click plays the first episode of the first season immediately (§43).
        selectedItem = series
        lifecycleScope.launch {
            try {
                val episodes = withContext(Dispatchers.IO) {
                    UiData.content(this@SeriesActivity).episodesOf(series.id, 0)
                }
                val first = episodes.minByOrNull { (it.season ?: 1) * 10000 + (it.episode ?: 0) }
                if (first != null) {
                    selectedSeason = first.season ?: 1
                    openEpisode(first)
                } else {
                    ErrorReporter.reportTechnical(
                        this@SeriesActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                        "series", "double-click-no-episode",
                        mapOf("kind" to "SERIES", "episodeCount" to "0"),
                    )
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@SeriesActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "series", "open-first-episode", throwable,
                    mapOf("kind" to "SERIES"),
                )
            }
        }
    }

    private fun toggleFav(series: SeriesEntity) {
        write(area = "favorites", operation = "toggle-series") {
            UiData.content(this).toggleFavorite(
                series.profileId, M3uParser.ContentKind.SERIES, series.id,
            )
        }
        val updated = series.copy(isFavorite = !series.isFavorite)
        val index = items.indexOfFirst { it.id == series.id }
        if (index >= 0) items[index] = updated
        selectedItem = updated
        showDetail(updated)
        itemAdapter.setItems(
            items.map {
                ListRowAdapter.RowItem(
                    it.id, it.displayNameOverride ?: it.title,
                    isFavorite = it.isFavorite, showStar = it.isFavorite,
                )
            },
        )
    }

    private fun openItemMgmt(item: ListRowAdapter.RowItem) {
        val series = items.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forItem(
            series.profileId, series.packageId, series.id,
            series.displayNameOverride ?: series.title,
            M3uParser.ContentKind.SERIES, series.isFavorite, false,
        )
        panel.onChanged = { loadPackages(forceContent = true) }
        panel.show(supportFragmentManager, "mgmt")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val focused = currentFocus ?: return super.onKeyDown(keyCode, event)
            val pkgPos = rvPackages.getChildAdapterPosition(focused)
            if (pkgPos >= 0) {
                pkgAdapter.itemAt(pkgPos)?.let { openPackageMgmt(it) }
                return true
            }
            val itemPos = rvItems.getChildAdapterPosition(focused)
            if (itemPos >= 0) {
                itemAdapter.itemAt(itemPos)?.let { openItemMgmt(it) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** BACK closes the episode menu first (one press per layer). */
    override fun onAurumBack() {
        if (epMenuRoot.visibility == View.VISIBLE) {
            epMenuRoot.visibility = View.GONE
            return
        }
        super.onAurumBack()
    }
}
