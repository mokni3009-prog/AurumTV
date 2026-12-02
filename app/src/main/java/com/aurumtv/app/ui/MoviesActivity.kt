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
        onLongPress = { item, _ -> openPackageMgmt(item) },
        onRegisterLongPress = { view, handler -> registerLongPress(view, handler) },
    )
    private val itemAdapter = ListRowAdapter(
        onFocus = { item, _ -> onItemFocused(item) },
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
        loadPackages()
    }

    override fun onResume() {
        super.onResume()
        loadPackages()
    }

    private fun loadPackages() {
        load(
            block = {
                UiData.content(this).mergedPackages(M3uParser.ContentKind.FILM)
            },
            onResult = { pkgs ->
            packages = pkgs
            pkgAdapter.setItems(
                listOf(ListRowAdapter.RowItem(ContentStore.ALL_PACKAGES_ID, getString(R.string.all_movies))) +
                    pkgs.map {
                        ListRowAdapter.RowItem(it.id, it.displayNameOverride ?: it.name, isLocked = it.locked)
                    },
            )
            if (pkgAdapter.itemCount > 0) {
                restoreFocus("movies_pkgs", rvPackages.getChildAt(0) ?: rvPackages) { id ->
                    val pos = pkgAdapter.positionOf(id)
                    if (pos >= 0) rvPackages.layoutManager?.findViewByPosition(pos) else null
                }
            }
        },
        )
    }

    private fun onPackageFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("movies_pkgs", item.stableId)
        if (item.stableId == selectedPackageId) return
        selectedPackageId = item.stableId
        loadPage(0)
    }

    private fun openPackageMgmt(item: ListRowAdapter.RowItem) {
        if (item.stableId == ContentStore.ALL_PACKAGES_ID) return
        val pkg = packages.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forPackage(
            pkg.profileId, pkg.id, pkg.displayNameOverride ?: pkg.name,
            M3uParser.ContentKind.FILM, pkg.locked, false,
        )
        panel.onChanged = { loadPackages() }
        panel.show(supportFragmentManager, "mgmt")
    }

    private fun loadPage(page: Int) {
        if (itemLoading) return
        itemLoading = true
        if (page == 0) {
            items.clear()
            itemAdapter.setItems(emptyList())
            itemEndReached = false
        }
        val pkgId = selectedPackageId
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) {
                UiData.content(this@MoviesActivity).moviesByPackage(pkgId, page)
            }
            itemLoading = false
            if (pkgId != selectedPackageId) return@launch
            if (batch.isEmpty()) itemEndReached = true
            else {
                items += batch
                if (batch.size < ContentStore.PAGE_SIZE) itemEndReached = true
            }
            itemPage = page
            itemAdapter.setItems(
                items.map {
                    ListRowAdapter.RowItem(
                        it.id, it.displayNameOverride ?: it.name,
                        isFavorite = it.isFavorite, showStar = it.isFavorite,
                    )
                },
            )
            moviesEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            if (page == 0 && items.isNotEmpty()) {
                selectedItem = items[0]
                showDetail(items[0])
            }
        }
    }

    private fun loadNextPage() {
        if (!itemLoading && !itemEndReached) loadPage(itemPage + 1)
    }

    private fun onItemFocused(item: ListRowAdapter.RowItem) {
        FocusMemory.save("movies_items", item.stableId)
        val movie = items.firstOrNull { it.id == item.stableId } ?: return
        selectedItem = movie
        showDetail(movie)
    }

    private fun showDetail(movie: MovieEntity) {
        detailPanel.visibility = View.VISIBLE
        detailArt.load(movie.posterUrl ?: movie.logoUrl) {
            placeholder(R.drawable.bg_art)
            error(R.drawable.bg_art)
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
        write {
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

    private fun showChannelRowsRefresh() {
        itemAdapter.setItems(
            items.map {
                ListRowAdapter.RowItem(
                    it.id, it.displayNameOverride ?: it.name,
                    isFavorite = it.isFavorite, showStar = it.isFavorite,
                )
            },
        )
    }

    private fun openItemMgmt(item: ListRowAdapter.RowItem) {
        val movie = items.firstOrNull { it.id == item.stableId } ?: return
        val panel = ManagementPanel.forItem(
            movie.profileId, movie.packageId, movie.id,
            movie.displayNameOverride ?: movie.name,
            M3uParser.ContentKind.FILM, movie.isFavorite, false,
        )
        panel.onChanged = { loadPage(0) }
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
