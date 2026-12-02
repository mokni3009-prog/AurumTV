package com.aurumtv.app.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.settings.KidsLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Recherche (prototype #search): search field with initial focus,
 * grouped results (channels / movies / series), and — when the field
 * is empty — «Continuer à regarder» + «Récemment regardé».
 * Search runs on IO on every keystroke with the previous query
 * cancelled — no debounce, no throttle (§43: local Room search is
 * fast; the UI never waits). A locked item shows name + poster only,
 * synopsis hidden (kids-lock, D35).
 * BACK: double-BACK exit (D46) — root screen.
 */
class SearchActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.SEARCH
    override val sidebarCollapsesInLists: Boolean = false
    override val exitOnBack: Boolean = true

    private lateinit var searchField: EditText
    private lateinit var searchEmpty: View
    private lateinit var searchGrouped: View
    private lateinit var searchEmptyResults: TextView
    private lateinit var rvContinue: RecyclerView
    private lateinit var rvRecent: RecyclerView
    private lateinit var rvSearchChannels: RecyclerView
    private lateinit var rvSearchMovies: RecyclerView
    private lateinit var rvSearchSeries: RecyclerView

    private var searchJob: Job? = null
    private var emptyLoadSeq = 0
    private var searchSeq = 0
    private var packageLocked: Map<String, Boolean> = emptyMap()

    private val continueAdapter = SearchRowAdapter(
        onClick = { item, _ -> openSearchRow(item) },
    )
    private val recentAdapter = SearchRowAdapter(
        onClick = { item, _ -> openSearchRow(item) },
    )
    private val chanAdapter = SearchRowAdapter(
        onClick = { item, _ -> openSearchRow(item) },
    )
    private val movieAdapter = SearchRowAdapter(
        onClick = { item, _ -> openSearchRow(item) },
    )
    private val seriesAdapter = SearchRowAdapter(
        onClick = { item, _ -> openSearchRow(item) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_search)
        searchField = findViewById(R.id.searchField)
        searchEmpty = findViewById(R.id.searchEmpty)
        searchGrouped = findViewById(R.id.searchGrouped)
        searchEmptyResults = findViewById(R.id.searchEmptyResults)
        rvContinue = findViewById(R.id.rvContinue)
        rvRecent = findViewById(R.id.rvRecent)
        rvSearchChannels = findViewById(R.id.rvSearchChannels)
        rvSearchMovies = findViewById(R.id.rvSearchMovies)
        rvSearchSeries = findViewById(R.id.rvSearchSeries)

        for ((rv, adapter) in listOf(
            rvContinue to continueAdapter,
            rvRecent to recentAdapter,
            rvSearchChannels to chanAdapter,
            rvSearchMovies to movieAdapter,
            rvSearchSeries to seriesAdapter,
        )) {
            rv.layoutManager = LinearLayoutManager(this)
            rv.adapter = adapter
        }

        registerHighlightOwner(continueAdapter)
        registerHighlightOwner(recentAdapter)
        registerHighlightOwner(chanAdapter)
        registerHighlightOwner(movieAdapter)
        registerHighlightOwner(seriesAdapter)
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                runSearch(s?.toString().orEmpty())
            }
        })
        // Initial focus: the search field (task rule).
        focusSoon(searchField)
        loadEmptySections()
    }

    private fun loadEmptySections() {
        val seq = ++emptyLoadSeq
        lifecycleScope.launch {
            try {
                val (contRows, recentRows) = withContext(Dispatchers.IO) {
                    val store = UiData.content(this@SearchActivity)
                    packageLocked = store.mergedPackages(M3uParser.ContentKind.CHANNEL)
                        .associate { it.id to it.locked } +
                        store.mergedPackages(M3uParser.ContentKind.FILM)
                            .associate { it.id to it.locked } +
                        store.mergedPackages(M3uParser.ContentKind.SERIES)
                            .associate { it.id to it.locked }
                    val locked = { packageId: String ->
                        packageLocked[packageId] == true && !KidsLock.isSessionUnlocked()
                    }
                    val cont = store.continueWatching().mapNotNull { item ->
                        toRow(store, item, locked)
                    }
                    val recent = store.recentlyWatched().mapNotNull { item ->
                        toRow(store, item, locked)
                    }
                    cont to recent
                }
                if (seq != emptyLoadSeq) return@launch
                continueAdapter.setItems(contRows)
                recentAdapter.setItems(recentRows)
                showEmpty()
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != emptyLoadSeq) return@launch
                ErrorReporter.reportThrowable(
                    this@SearchActivity, ErrorReporter.TYPE_SEARCH_ERROR,
                    "search", "load-empty-sections", throwable,
                )
                showEmpty()
            }
        }
    }

    /** Resolve a ResumeItem to a display row (name + poster + progress). IO thread only. */
    private suspend fun toRow(
        store: ContentStore,
        item: ContentStore.ResumeItem,
        locked: (String) -> Boolean,
    ): SearchRowAdapter.SearchRowItem? {
        return when (item.kind) {
            M3uParser.ContentKind.CHANNEL.name -> store.channelById(item.contentKey)?.let {
                SearchRowAdapter.SearchRowItem(
                    it.id, item.kind, it.displayNameOverride ?: it.name, "",
                    it.logoUrl, isLocked = locked(it.packageId),
                )
            }
            M3uParser.ContentKind.FILM.name -> store.movieById(item.contentKey)?.let {
                val pct = if (item.durationMs > 0) item.positionMs.toFloat() / item.durationMs else null
                SearchRowAdapter.SearchRowItem(
                    it.id, item.kind, it.displayNameOverride ?: it.name,
                    it.description ?: "", it.posterUrl,
                    progress01 = pct,
                    pctText = pct?.let { "${(it * 100).toInt()}%" },
                    isLocked = locked(it.packageId),
                )
            }
            else -> store.seriesById(item.contentKey)?.let {
                val pct = if (item.durationMs > 0) item.positionMs.toFloat() / item.durationMs else null
                SearchRowAdapter.SearchRowItem(
                    it.id, item.kind, it.displayNameOverride ?: it.title,
                    it.description ?: "", it.posterUrl,
                    progress01 = pct,
                    pctText = pct?.let { "${(it * 100).toInt()}%" },
                    isLocked = locked(it.packageId),
                )
            }
        }
    }

    private fun runSearch(query: String) {
        searchJob?.cancel()
        val seq = ++searchSeq
        if (query.trim().length < 2) {
            showEmpty()
            return
        }
        searchJob = lifecycleScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    UiData.content(this@SearchActivity).search(query)
                }
                if (seq != searchSeq) return@launch
                val chanRows = results.channels.map {
                    SearchRowAdapter.SearchRowItem(
                        it.id, M3uParser.ContentKind.CHANNEL.name,
                        it.displayNameOverride ?: it.name, "", it.logoUrl,
                        isLocked = isLockedPackage(it.packageId),
                    )
                }
                val movieRows = results.movies.map {
                    SearchRowAdapter.SearchRowItem(
                        it.id, M3uParser.ContentKind.FILM.name,
                        it.displayNameOverride ?: it.name,
                        if (KidsLock.searchDisplay(isLockedPackage(it.packageId)) ==
                            KidsLock.SearchDisplay.NAME_AND_POSTER_ONLY
                        ) "" else (it.description ?: ""),
                        it.posterUrl, isLocked = isLockedPackage(it.packageId),
                    )
                }
                val seriesRows = results.series.map {
                    SearchRowAdapter.SearchRowItem(
                        it.id, M3uParser.ContentKind.SERIES.name,
                        it.displayNameOverride ?: it.title,
                        if (KidsLock.searchDisplay(isLockedPackage(it.packageId)) ==
                            KidsLock.SearchDisplay.NAME_AND_POSTER_ONLY
                        ) "" else (it.description ?: ""),
                        it.posterUrl, isLocked = isLockedPackage(it.packageId),
                    )
                }
                chanAdapter.setItems(chanRows)
                movieAdapter.setItems(movieRows)
                seriesAdapter.setItems(seriesRows)
                val total = chanRows.size + movieRows.size + seriesRows.size
                searchEmpty.visibility = View.GONE
                searchGrouped.visibility = if (total > 0) View.VISIBLE else View.GONE
                searchEmptyResults.visibility = if (total == 0) View.VISIBLE else View.GONE
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                if (seq != searchSeq) return@launch
                // Query text itself is user input and is never reported;
                // only its length bucket is technical metadata.
                ErrorReporter.reportThrowable(
                    this@SearchActivity, ErrorReporter.TYPE_SEARCH_ERROR,
                    "search", "run-search", throwable,
                    mapOf("queryLength" to query.trim().length.toString()),
                )
                searchEmpty.visibility = View.GONE
                searchGrouped.visibility = View.GONE
                searchEmptyResults.visibility = View.VISIBLE
            }
        }
    }

    private fun isLockedPackage(packageId: String): Boolean =
        packageLocked[packageId] == true && !KidsLock.isSessionUnlocked()

    private fun showEmpty() {
        searchEmpty.visibility = View.VISIBLE
        searchGrouped.visibility = View.GONE
        searchEmptyResults.visibility = View.GONE
    }

    private fun openSearchRow(item: SearchRowAdapter.SearchRowItem) {
        when (item.kind) {
            M3uParser.ContentKind.CHANNEL.name -> {
                lifecycleScope.launch {
                    val channel = try {
                        withContext(Dispatchers.IO) {
                            UiData.content(this@SearchActivity).channelById(item.stableId)
                        }
                    } catch (throwable: Throwable) {
                        if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                        ErrorReporter.reportThrowable(
                            this@SearchActivity, ErrorReporter.TYPE_SEARCH_ERROR,
                            "search", "open-channel", throwable,
                            mapOf("kind" to "CHANNEL"),
                        )
                        null
                    }
                    if (channel == null) {
                        ErrorReporter.reportTechnical(
                            this@SearchActivity, ErrorReporter.TYPE_SEARCH_ERROR,
                            "search", "open-channel-missing",
                            mapOf("kind" to "CHANNEL"),
                        )
                        return@launch
                    }
                    ParentalGate.openIfUnlocked(this@SearchActivity, item.isLocked) {
                        openPlayer(
                            url = channel.url,
                            title = channel.displayNameOverride ?: channel.name,
                            isLive = true,
                            contentKind = M3uParser.ContentKind.CHANNEL.name,
                            contentId = channel.id,
                            profileId = channel.profileId,
                        )
                    }
                }
            }
            M3uParser.ContentKind.FILM.name -> openDetail(item, M3uParser.ContentKind.FILM)
            else -> openDetail(item, M3uParser.ContentKind.SERIES)
        }
    }

    private fun openDetail(item: SearchRowAdapter.SearchRowItem, kind: M3uParser.ContentKind) {
        val intent = android.content.Intent(this, DetailActivity::class.java).apply {
            putExtra(NavArgs.EXTRA_CONTENT_KIND, kind.name)
            if (kind == M3uParser.ContentKind.FILM) putExtra(NavArgs.EXTRA_MOVIE_ID, item.stableId)
            else putExtra(NavArgs.EXTRA_SERIES_ID, item.stableId)
        }
        startActivity(intent)
        overridePendingTransition(0, 0)
    }
}
