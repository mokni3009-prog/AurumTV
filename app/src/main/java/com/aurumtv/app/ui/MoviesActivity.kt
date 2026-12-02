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
import coil.load
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.MovieEntity
import com.aurumtv.app.data.PackageEntity
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Movies (prototype #movies): packages / movie names / detail panel.
 * The detail panel follows focus (poster, title, meta, description,
 * «Regarder» + favourite). Double-click a name opens the player
 * immediately (§43). MENU / long-press opens the §41 management
 * window. BACK: double-BACK exit (D46) — root screen.
 */
class MoviesActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.MOVIES
    override val sidebarCollapsesInLists: Boolean = true
    override val exitOnBack: Boolean = true

    private lateinit var rvPackages: RecyclerView
    private lateinit var rvItems: RecyclerView
    private lateinit var detailPanel: View
    private lateinit var detailArt: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailRating: TextView
    private lateinit var detailDesc: TextView
    private lateinit var btnDetailPlay: Button
    private lateinit var btnDetailFav: Button
    private lateinit var moviesEmpty: View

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

    private var packages: List<PackageEntity> = emptyList()
    private var selectedPackageId: String = ContentStore.ALL_PACKAGES_ID
    private var items: MutableList<MovieEntity> = mutableListOf()
    private var itemPage = 0
    private var itemLoading = false
    private var itemEndReached = false
    private var selectedItem: MovieEntity? = null
    private var loadJob: Job? = null
    private var packageLocked: Map<String, Boolean> = emptyMap()
    private var packageLoadSeq = 0
    private var contentLoadSeq = 0
    private var loadedPackageId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_movies)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_movies)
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
        detailRating = findViewById(R.id.detailRating)
        detailDesc = findViewById(R.id.detailDesc)
        btnDetailPlay = findViewById(R.id.btnDetailPlay)
        btnDetailFav = findViewById(R.id.btnDetailFav)
        moviesEmpty = findViewById(R.id.moviesEmpty)
        btnDetailPlay.setOnClickListener { selectedItem?.let { openMovie(it) } }
        btnDetailFav.setOnClickListener { selectedItem?.let { toggleFav(it) } }

        rvPackages.layoutManager = WrapLayoutManager(this)
        rvPackages.adapter = pkgAdapter
        rvPackages.setHasFixedSize(true)
        rvItems.layoutManager = WrapLayoutManager(this)
        rvItems.adapter = itemAdapter
        rvItems.setHasFixedSize(true)
        attachPaging(rvItems) { loadNextPage() }
        bindSidebarCollapseOnListEntry(rvPackages, rvItems)
        registerHighlightOwner(pkgAdapter)
        registerHighlightOwner(itemAdapter)
        loadPackages()
    }

    override fun onResume() {
        super.onResume()
        loadPackages()
    }

    private fun loadPackages(forceContent: Boolean = false) {
        val seq = ++packageLoadSeq
        load(
            area = "movies", operation = "load-packages",
            block = {
                UiData.content(this).mergedPackages(M3uParser.ContentKind.FILM)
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
                    listOf(ListRowAdapter.RowItem(ContentStore.ALL_PACKAGES_ID, getString(R.string.all_movies))) +
                        pkgs.map {
                            ListRowAdapter.RowItem(it.id, it.displayNameOverride ?: it.name, isLocked = it.locked)
                        },
                )
                ensureSelectedContent(forceContent)
                if (pkgAdapter.itemCount > 0) {
                    restoreFocus("movies_pkgs", rvPackages.getChildAt(0) ?: rvPackages) { id ->
                        val pos = pkgAdapter.positionOf(id)
                        if (pos >= 0) rvPackages.layoutManager?.findViewByPosition(pos) else null
                    }
                }
            },
            onError = {
                (moviesEmpty as TextView).setText(R.string.loading_error)
                moviesEmpty.visibility = View.VISIBLE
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
        loadJob?.cancel()
        itemLoading = false
        loadedPackageId = null
        items.clear()
        itemAdapter.setItems(emptyList())
        selectedItem = null
        detailPanel.visibility = View.GONE
        (moviesEmpty as TextView).setText(R.string.locked_toast)
        moviesEmpty.visibility = View.VISIBLE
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
        FocusMemory.save("movies_pkgs", item.stableId)
        selectPackage(item, openLocked = false)
    }

    private fun onPackageClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("movies_pkgs", item.stableId)
        selectPackage(item, openLocked = true)
    }

    private fun openPackageMgmt(item: ListRowAdapter.RowItem) {
        if (item.stableId == ContentStore.ALL_PACKAGES_ID) return
        val pkg = packages.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forPackage(
            pkg.profileId, pkg.id, pkg.displayNameOverride ?: pkg.name,
            M3uParser.ContentKind.FILM, pkg.locked, false,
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
            (moviesEmpty as TextView).setText(R.string.no_movie_pkg)
            moviesEmpty.visibility = View.GONE
        }
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            try {
                val (batch, totalCount) = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@MoviesActivity)
                    val rows = store.moviesByPackage(pkgId, page)
                    val total = if (page == 0 && rows.isEmpty()) {
                        store.countMoviesByPackage(pkgId)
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
                moviesEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                if (page == 0 && items.isEmpty() && packages.isNotEmpty()) {
                    ErrorReporter.reportTechnical(
                        this@MoviesActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                        "movies", "empty-content-page",
                        mapOf(
                            "kind" to "FILM",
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
                    screen = "movies", kind = "FILM",
                    packageCount = packages.size,
                    contentCount = items.size,
                    adapterCount = itemAdapter.itemCount,
                    emptyVisible = moviesEmpty.visibility == View.VISIBLE,
                    detailVisible = items.isEmpty() ||
                        detailPanel.visibility == View.VISIBLE,
                    selectedPresent = items.isEmpty() || selectedItem != null,
                    page = page,
                    wrongPackageCount = if (pkgId == ContentStore.ALL_PACKAGES_ID) {
                        items.count { movie -> packages.none { it.id == movie.packageId } }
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
                    this@MoviesActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "movies", "load-movies-page-$page", throwable,
                    mapOf("kind" to "FILM", "packageCount" to packages.size.toString()),
                )
                (moviesEmpty as TextView).setText(R.string.loading_error)
                moviesEmpty.visibility = View.VISIBLE
                detailPanel.visibility = View.GONE
            }
        }
    }

    private fun showItemRows() {
        itemAdapter.setItems(
            items.map {
                ListRowAdapter.RowItem(
                    it.id, it.displayNameOverride ?: it.name,
                    isFavorite = it.isFavorite, showStar = it.isFavorite,
                )
            },
        )
    }

    private fun loadNextPage() {
        if (!itemLoading && !itemEndReached) loadPage(itemPage + 1)
    }

    private fun onItemFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("movies_items", item.stableId)
        val movie = items.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("movie-focus-missing-row")
            return
        }
        selectedItem = movie
        showDetail(movie)
    }

    private fun showDetail(movie: MovieEntity) {
        detailPanel.visibility = View.VISIBLE
        detailArt.load(movie.posterUrl ?: movie.logoUrl) {
            placeholder(R.drawable.bg_art)
            error(R.drawable.bg_art)
            listener(onError = { _, result ->
                reportPosterError("movies", "FILM", result.throwable.javaClass.simpleName)
            })
        }
        detailTitle.text = movie.displayNameOverride ?: movie.name
        val meta = listOfNotNull(
            movie.year?.toString(),
            movie.durationSecs?.let { formatDuration(it) },
        ).joinToString(" · ")
        detailMeta.text = meta
        detailMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        detailRating.text = movie.rating ?: ""
        detailRating.visibility = if (movie.rating.isNullOrBlank()) View.GONE else View.VISIBLE
        detailDesc.text = movie.description ?: ""
        detailDesc.visibility = if (movie.description.isNullOrBlank()) View.GONE else View.VISIBLE
        btnDetailFav.setText(if (movie.isFavorite) R.string.in_favs else R.string.add_fav)
    }

    private fun formatDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return if (h > 0) "${h}h ${m}min" else "${m}min"
    }

    private fun openSelectedItem(item: ListRowAdapter.RowItem) {
        val movie = items.firstOrNull { it.id == item.stableId } ?: return
        openMovie(movie)
    }

    private fun openMovie(movie: MovieEntity) {
        openPlayer(
            url = movie.url,
            title = movie.displayNameOverride ?: movie.name,
            isLive = false,
            contentKind = M3uParser.ContentKind.FILM.name,
            contentId = movie.id,
            profileId = movie.profileId,
        )
    }

    private fun toggleFav(movie: MovieEntity) {
        write(area = "favorites", operation = "toggle-movie") {
            UiData.content(this).toggleFavorite(
                movie.profileId, M3uParser.ContentKind.FILM, movie.id,
            )
        }
        val updated = movie.copy(isFavorite = !movie.isFavorite)
        val index = items.indexOfFirst { it.id == movie.id }
        if (index >= 0) items[index] = updated
        selectedItem = updated
        showDetail(updated)
        showChannelRowsRefresh()
    }

    private fun showChannelRowsRefresh() = showItemRows()

    private fun onItemClicked(item: ListRowAdapter.RowItem) {
        FocusMemory.save("movies_items", item.stableId)
        val movie = items.firstOrNull { it.id == item.stableId } ?: run {
            reportUiAnomaly("movie-click-missing-row")
            return
        }
        selectedItem = movie
        showDetail(movie)
    }

    private fun openItemMgmt(item: ListRowAdapter.RowItem) {
        val movie = items.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forItem(
            movie.profileId, movie.packageId, movie.id,
            movie.displayNameOverride ?: movie.name,
            M3uParser.ContentKind.FILM, movie.isFavorite, false,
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
}
