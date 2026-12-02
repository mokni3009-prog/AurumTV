package com.aurumtv.app.ui

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Favori (prototype #favs): 3 sections — channels / movies / series.
 * Each column: list + empty state («Aucun favori» + «Parcourir →»)
 * + always-visible dashed add button (D40: '+' merges into Favori).
 * Initial focus: first item in the first non-empty section.
 * Click a channel → player; click a movie/series → full detail.
 * The ★ removes the favourite immediately, both ways.
 * BACK: double-BACK exit (D46) — root screen.
 */
class FavoritesActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.FAVORITES
    override val sidebarCollapsesInLists: Boolean = true
    override val exitOnBack: Boolean = true

    private lateinit var rvFavChannels: RecyclerView
    private lateinit var rvFavMovies: RecyclerView
    private lateinit var rvFavSeries: RecyclerView
    private lateinit var favEmptyChannels: LinearLayout
    private lateinit var favEmptyMovies: LinearLayout
    private lateinit var favEmptySeries: LinearLayout

    private val chanAdapter = FavRowAdapter(
        onClick = { item, _ -> openFavChannel(item) },
        onRemove = { item, _ -> removeFav(M3uParser.ContentKind.CHANNEL, item) },
    )
    private val movieAdapter = FavRowAdapter(
        onClick = { item, _ -> openFavDetail(M3uParser.ContentKind.FILM, item) },
        onRemove = { item, _ -> removeFav(M3uParser.ContentKind.FILM, item) },
    )
    private val seriesAdapter = FavRowAdapter(
        onClick = { item, _ -> openFavDetail(M3uParser.ContentKind.SERIES, item) },
        onRemove = { item, _ -> removeFav(M3uParser.ContentKind.SERIES, item) },
    )

    /** stableId → profileId, so removal knows which profile owns the row. */
    private var favProfileIds: Map<String, String> = emptyMap()
    private var loadSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_favorites)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_fav)
        findViewById<View>(R.id.searchPill).setOnClickListener {
            startActivity(android.content.Intent(this, SearchActivity::class.java))
            overridePendingTransition(0, 0)
        }
        rvFavChannels = findViewById(R.id.rvFavChannels)
        rvFavMovies = findViewById(R.id.rvFavMovies)
        rvFavSeries = findViewById(R.id.rvFavSeries)
        favEmptyChannels = findViewById(R.id.favEmptyChannels)
        favEmptyMovies = findViewById(R.id.favEmptyMovies)
        favEmptySeries = findViewById(R.id.favEmptySeries)

        for (rv in listOf(rvFavChannels, rvFavMovies, rvFavSeries)) {
            rv.layoutManager = LinearLayoutManager(this)
            rv.setHasFixedSize(true)
        }
        rvFavChannels.adapter = chanAdapter
        rvFavMovies.adapter = movieAdapter
        rvFavSeries.adapter = seriesAdapter
        bindSidebarCollapseOnListEntry(rvFavChannels, rvFavMovies, rvFavSeries)
        registerHighlightOwner(chanAdapter)
        registerHighlightOwner(movieAdapter)
        registerHighlightOwner(seriesAdapter)

        findViewById<Button>(R.id.favBrowseChannels).setOnClickListener { navigateTo(AurumSidebar.Screen.LIVE) }
        findViewById<Button>(R.id.favBrowseMovies).setOnClickListener { navigateTo(AurumSidebar.Screen.MOVIES) }
        findViewById<Button>(R.id.favBrowseSeries).setOnClickListener { navigateTo(AurumSidebar.Screen.SERIES) }
        findViewById<Button>(R.id.favAddChannels).setOnClickListener { navigateTo(AurumSidebar.Screen.LIVE) }
        findViewById<Button>(R.id.favAddMovies).setOnClickListener { navigateTo(AurumSidebar.Screen.MOVIES) }
        findViewById<Button>(R.id.favAddSeries).setOnClickListener { navigateTo(AurumSidebar.Screen.SERIES) }

        loadFavorites()
    }

    override fun onResume() {
        super.onResume()
        loadFavorites()
    }

    private fun loadFavorites() {
        val seq = ++loadSeq
        lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@FavoritesActivity)
                    val chans = store.favorites(M3uParser.ContentKind.CHANNEL)
                    val movies = store.favorites(M3uParser.ContentKind.FILM)
                    val series = store.favorites(M3uParser.ContentKind.SERIES)
                    val chanRows = chans.mapNotNull { fav ->
                        store.channelById(fav.contentKey)?.let {
                            FavRowAdapter.FavRowItem(
                                it.id, M3uParser.ContentKind.CHANNEL.name,
                                it.displayNameOverride ?: it.name, "", it.logoUrl,
                            )
                        }
                    }
                    val movieRows = movies.mapNotNull { fav ->
                        store.movieById(fav.contentKey)?.let {
                            FavRowAdapter.FavRowItem(
                                it.id, M3uParser.ContentKind.FILM.name,
                                it.displayNameOverride ?: it.name, "", it.posterUrl,
                            )
                        }
                    }
                    val seriesRows = series.mapNotNull { fav ->
                        store.seriesById(fav.contentKey)?.let {
                            FavRowAdapter.FavRowItem(
                                it.id, M3uParser.ContentKind.SERIES.name,
                                it.displayNameOverride ?: it.title, "", it.posterUrl,
                            )
                        }
                    }
                    val profileMap = (chans + movies + series)
                        .associate { it.contentKey to it.profileId }
                    val orphanCount = (chans.size - chanRows.size) +
                        (movies.size - movieRows.size) + (series.size - seriesRows.size)
                    Triple(chanRows, movieRows, seriesRows) to (profileMap to orphanCount)
                }
                if (seq != loadSeq) return@launch
                favProfileIds = data.second.first
                if (data.second.second > 0) {
                    ErrorReporter.reportTechnical(
                        this@FavoritesActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                        "favorites", "orphan-favorite-rows",
                        mapOf("orphanCount" to data.second.second.toString()),
                    )
                }
                chanAdapter.setItems(data.first.first)
                movieAdapter.setItems(data.first.second)
                seriesAdapter.setItems(data.first.third)
                favEmptyChannels.visibility = if (data.first.first.isEmpty()) View.VISIBLE else View.GONE
                favEmptyMovies.visibility = if (data.first.second.isEmpty()) View.VISIBLE else View.GONE
                favEmptySeries.visibility = if (data.first.third.isEmpty()) View.VISIBLE else View.GONE
                if (sidebar?.isCollapsed() != true) return@launch
                val first = when {
                    data.first.first.isNotEmpty() -> rvFavChannels
                    data.first.second.isNotEmpty() -> rvFavMovies
                    data.first.third.isNotEmpty() -> rvFavSeries
                    else -> findViewById<Button>(R.id.favBrowseChannels)
                }
                focusSoon((first as? ViewGroup)?.getChildAt(0) ?: first)
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != loadSeq) return@launch
                ErrorReporter.reportThrowable(
                    this@FavoritesActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                    "favorites", "load-favorites", throwable,
                )
                favEmptyChannels.visibility = View.VISIBLE
                favEmptyMovies.visibility = View.VISIBLE
                favEmptySeries.visibility = View.VISIBLE
            }
        }
    }

    private fun openFavChannel(item: FavRowAdapter.FavRowItem) {
        lifecycleScope.launch {
            try {
                val channel = withContext(Dispatchers.IO) {
                    UiData.content(this@FavoritesActivity).channelById(item.stableId)
                }
                if (channel == null) {
                    ErrorReporter.reportTechnical(
                        this@FavoritesActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                        "favorites", "open-channel-missing",
                        mapOf("kind" to "CHANNEL"),
                    )
                    return@launch
                }
                openPlayer(
                    url = channel.url,
                    title = channel.displayNameOverride ?: channel.name,
                    isLive = true,
                    contentKind = M3uParser.ContentKind.CHANNEL.name,
                    contentId = channel.id,
                    profileId = channel.profileId,
                )
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@FavoritesActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                    "favorites", "open-channel", throwable,
                    mapOf("kind" to "CHANNEL"),
                )
            }
        }
    }

    private fun openFavDetail(kind: M3uParser.ContentKind, item: FavRowAdapter.FavRowItem) {
        val intent = android.content.Intent(this, DetailActivity::class.java).apply {
            putExtra(NavArgs.EXTRA_CONTENT_KIND, kind.name)
            if (kind == M3uParser.ContentKind.FILM) putExtra(NavArgs.EXTRA_MOVIE_ID, item.stableId)
            else putExtra(NavArgs.EXTRA_SERIES_ID, item.stableId)
        }
        startActivity(intent)
        overridePendingTransition(0, 0)
    }

    private fun removeFav(kind: M3uParser.ContentKind, item: FavRowAdapter.FavRowItem) {
        val profileId = favProfileIds[item.stableId] ?: run {
            ErrorReporter.reportTechnical(
                this, ErrorReporter.TYPE_FAVORITES_ERROR,
                "favorites", "remove-missing-profile",
                mapOf("kind" to kind.name),
            )
            return
        }
        write(area = "favorites", operation = "remove-${kind.name.lowercase()}") {
            UiData.content(this).toggleFavorite(profileId, kind, item.stableId)
        }
        loadFavorites()
    }
}
