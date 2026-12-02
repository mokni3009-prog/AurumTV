package com.aurumtv.app.ui

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.EpisodeEntity
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.MovieEntity
import com.aurumtv.app.data.SeriesEntity
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full detail (prototype #detail): poster art with rating badge,
 * Cinzel title, gold meta, description, info grid, «Regarder» +
 * favourite + back actions; series add seasons + episode list.
 * Initial focus: «Regarder».
 *
 * DATA GAP (surfaced, not decided): MovieEntity / SeriesEntity carry
 * no cast, director/creator, country or language fields, so the
 * prototype's «Casting» row and director/creator/country/language
 * grid cells have nothing to show — they are hidden rather than
 * filled with invented data. The info grid shows only real fields
 * (year, duration, package, seasons).
 */
class DetailActivity : AurumActivity() {

    private lateinit var fdArt: ImageView
    private lateinit var fdRating: TextView
    private lateinit var fdTitle: TextView
    private lateinit var fdMeta: TextView
    private lateinit var fdDesc: TextView
    private lateinit var castScroll: View
    private lateinit var fdGrid: RecyclerView
    private lateinit var btnWatch: Button
    private lateinit var btnFav: Button
    private lateinit var btnBack: Button
    private lateinit var fdSeriesSection: View
    private lateinit var fdSeasonSeg: LinearLayout
    private lateinit var fdEpisodes: RecyclerView

    private var kind: M3uParser.ContentKind = M3uParser.ContentKind.FILM
    private var movie: MovieEntity? = null
    private var series: SeriesEntity? = null
    private var isFavorite: Boolean = false
    private var episodesBySeason: Map<Int, List<EpisodeEntity>> = emptyMap()
    private var selectedSeason: Int = 1

    private val episodeAdapter = EpisodeAdapter(
        menu = false,
        onClick = { item, _ -> onEpisodeClicked(item) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        fdArt = findViewById(R.id.fdArt)
        fdRating = findViewById(R.id.fdRating)
        fdTitle = findViewById(R.id.fdTitle)
        fdMeta = findViewById(R.id.fdMeta)
        fdDesc = findViewById(R.id.fdDesc)
        castScroll = findViewById(R.id.castScroll)
        fdGrid = findViewById(R.id.fdGrid)
        btnWatch = findViewById(R.id.btnWatch)
        btnFav = findViewById(R.id.btnFav)
        btnBack = findViewById(R.id.btnBack)
        fdSeriesSection = findViewById(R.id.fdSeriesSection)
        fdSeasonSeg = findViewById(R.id.fdSeasonSeg)
        fdEpisodes = findViewById(R.id.fdEpisodes)

        fdGrid.layoutManager = GridLayoutManager(this, 2)
        fdEpisodes.layoutManager = LinearLayoutManager(this)
        fdEpisodes.adapter = episodeAdapter

        kind = M3uParser.ContentKind.valueOf(
            intent.getStringExtra(NavArgs.EXTRA_CONTENT_KIND)
                ?: M3uParser.ContentKind.FILM.name,
        )
        btnWatch.setOnClickListener { watch() }
        btnFav.setOnClickListener { toggleFav() }
        btnBack.setOnClickListener { finish() }
        btnBack.setText(if (kind == M3uParser.ContentKind.FILM) R.string.back_movies else R.string.back_series)

        loadContent()
        // Initial focus: «Regarder».
        focusSoon(btnWatch)
    }

    private fun loadContent() {
        lifecycleScope.launch {
            try {
            val data = withContext(Dispatchers.IO) {
                val store = UiData.content(this@DetailActivity)
                if (kind == M3uParser.ContentKind.FILM) {
                    val id = intent.getStringExtra(NavArgs.EXTRA_MOVIE_ID) ?: ""
                    val m = store.movieById(id)
                    val pkg = m?.let { store.packageById(it.packageId) }
                    Triple(m, null as SeriesEntity?, pkg?.let { it.displayNameOverride ?: it.name } ?: "")
                } else {
                    val id = intent.getStringExtra(NavArgs.EXTRA_SERIES_ID) ?: ""
                    val s = store.seriesById(id)
                    val pkg = s?.let { store.packageById(it.packageId) }
                    Triple(null, s, pkg?.let { it.displayNameOverride ?: it.name } ?: "")
                }
            }
            movie = data.first
            series = data.second
            val pkgName = data.third
            if (movie == null && series == null) {
                ErrorReporter.reportTechnical(
                    this@DetailActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                    "detail", "content-missing",
                    mapOf("kind" to kind.name),
                )
            }
            movie?.let { showMovie(it, pkgName) }
            series?.let { showSeries(it, pkgName) }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@DetailActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "detail", "load-content", throwable,
                    mapOf("kind" to kind.name),
                )
            }
        }
    }

    private fun showMovie(m: MovieEntity, pkgName: String) {
        fdArt.load(m.posterUrl ?: m.logoUrl) {
            placeholder(R.drawable.bg_art)
            error(R.drawable.bg_art)
        }
        fdRating.text = m.rating ?: ""
        fdRating.visibility = if (m.rating.isNullOrBlank()) View.GONE else View.VISIBLE
        fdTitle.text = m.displayNameOverride ?: m.name
        fdMeta.text = listOfNotNull(m.year?.toString(), m.durationSecs?.let { "${it / 60} min" })
            .joinToString(" · ")
        fdDesc.text = m.description ?: ""
        fdDesc.visibility = if (m.description.isNullOrBlank()) View.GONE else View.VISIBLE
        // No cast data exists in the data layer — the row stays hidden.
        castScroll.visibility = View.GONE
        isFavorite = m.isFavorite
        btnFav.setText(if (isFavorite) R.string.in_favs else R.string.add_fav)
        fdGrid.adapter = GridAdapter(
            listOfNotNull(
                m.year?.let { getString(R.string.grid_year) to it.toString() },
                m.durationSecs?.let { getString(R.string.grid_duration) to "${it / 60} min" },
                pkgName.takeIf { it.isNotEmpty() }?.let { getString(R.string.grid_package) to it },
            ),
        )
        fdSeriesSection.visibility = View.GONE
    }

    private fun showSeries(s: SeriesEntity, pkgName: String) {
        fdArt.load(s.posterUrl) {
            placeholder(R.drawable.bg_art)
            error(R.drawable.bg_art)
        }
        fdRating.text = s.rating ?: ""
        fdRating.visibility = if (s.rating.isNullOrBlank()) View.GONE else View.VISIBLE
        fdTitle.text = s.displayNameOverride ?: s.title
        fdMeta.text = s.year?.toString() ?: ""
        fdDesc.text = s.description ?: ""
        fdDesc.visibility = if (s.description.isNullOrBlank()) View.GONE else View.VISIBLE
        castScroll.visibility = View.GONE
        isFavorite = s.isFavorite
        btnFav.setText(if (isFavorite) R.string.in_favs else R.string.add_fav)
        fdSeriesSection.visibility = View.VISIBLE
        loadEpisodes(s, pkgName)
    }

    private fun loadEpisodes(s: SeriesEntity, pkgName: String) {
        lifecycleScope.launch {
            try {
            val episodes = withContext(Dispatchers.IO) {
                val store = UiData.content(this@DetailActivity)
                val all = mutableListOf<EpisodeEntity>()
                var page = 0
                while (all.size < ContentStore.MAX_EPISODES_PER_SERIES) {
                    val batch = store.episodesOf(s.id, page)
                    if (batch.isEmpty()) break
                    all += batch
                    if (batch.size < ContentStore.PAGE_SIZE) break
                    page++
                }
                all
            }
            if (series?.id != s.id) return@launch
            episodesBySeason = episodes.groupBy { it.season ?: 1 }.toSortedMap()
            selectedSeason = episodesBySeason.keys.firstOrNull() ?: 1
            fdGrid.adapter = GridAdapter(
                listOfNotNull(
                    s.year?.let { getString(R.string.grid_year) to it.toString() },
                    pkgName.takeIf { it.isNotEmpty() }?.let { getString(R.string.grid_package) to it },
                    episodesBySeason.size.takeIf { it > 0 }?.let {
                        getString(R.string.grid_seasons) to it.toString()
                    },
                ),
            )
            if (episodes.isEmpty()) {
                ErrorReporter.reportTechnical(
                    this@DetailActivity, ErrorReporter.TYPE_CONTENT_EMPTY,
                    "detail", "empty-episodes",
                    mapOf("kind" to "SERIES", "episodeCount" to "0"),
                )
            }
            showSeasonSeg()
            showEpisodes()
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@DetailActivity, ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                    "detail", "load-episodes", throwable,
                    mapOf("kind" to "SERIES"),
                )
            }
        }
    }

    private fun showSeasonSeg() {
        fdSeasonSeg.removeAllViews()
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
                    showEpisodes()
                }
            }
            fdSeasonSeg.addView(btn)
        }
        fdSeasonSeg.visibility = if (episodesBySeason.size > 1) View.VISIBLE else View.GONE
    }

    private fun showEpisodes() {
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
    }

    private fun onEpisodeClicked(item: EpisodeAdapter.EpisodeItem) {
        val episode = episodesBySeason[selectedSeason]?.firstOrNull { it.id == item.stableId } ?: return
        val s = series ?: return
        openEpisode(s, episode)
    }

    private fun watch() {
        movie?.let {
            startPlayer(it.url, it.displayNameOverride ?: it.name, it.id, it.profileId, 0L)
            return
        }
        val s = series ?: run {
            ErrorReporter.reportTechnical(
                this, ErrorReporter.TYPE_UI_ERROR,
                "detail", "watch-without-content",
                mapOf("kind" to kind.name),
            )
            return
        }
        val first = episodesBySeason[selectedSeason]?.firstOrNull()
            ?: episodesBySeason.values.firstOrNull()?.firstOrNull()
            ?: run {
                ErrorReporter.reportTechnical(
                    this, ErrorReporter.TYPE_CONTENT_EMPTY,
                    "detail", "watch-no-episode",
                    mapOf("kind" to "SERIES", "episodeCount" to "0"),
                )
                return
            }
        openEpisode(s, first)
    }

    private fun openEpisode(s: SeriesEntity, episode: EpisodeEntity) {
        startPlayer(
            episode.url,
            "${s.displayNameOverride ?: s.title} — ${episode.title}",
            s.id, s.profileId, episode.resumePositionMs,
            season = episode.season ?: 1,
            episodeIndex = episode.episode ?: 0,
        )
    }

    private fun startPlayer(
        url: String,
        title: String,
        contentId: String,
        profileId: String,
        positionMs: Long,
        season: Int = -1,
        episodeIndex: Int = -1,
    ) {
        val intent = android.content.Intent(this, PlayerActivity::class.java).apply {
            putExtra(NavArgs.EXTRA_URL, url)
            putExtra(NavArgs.EXTRA_TITLE, title)
            putExtra(NavArgs.EXTRA_IS_LIVE, false)
            putExtra(NavArgs.EXTRA_CONTENT_KIND, kind.name)
            putExtra(NavArgs.EXTRA_CHANNEL_ID, contentId)
            putExtra(NavArgs.EXTRA_PROFILE_ID, profileId)
            putExtra(NavArgs.EXTRA_SEASON, season)
            putExtra(NavArgs.EXTRA_EPISODE_INDEX, episodeIndex)
            putExtra(NavArgs.EXTRA_POSITION_MS, positionMs)
        }
        try {
            startActivity(intent)
            overridePendingTransition(0, 0)
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                this, ErrorReporter.TYPE_NAVIGATION_ERROR,
                "detail", "open-player", throwable,
                mapOf("kind" to kind.name),
            )
        }
    }

    private fun toggleFav() {
        val store = UiData.content(this)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val result = movie?.let {
                    store.toggleFavorite(it.profileId, M3uParser.ContentKind.FILM, it.id)
                } ?: series?.let {
                    store.toggleFavorite(it.profileId, M3uParser.ContentKind.SERIES, it.id)
                }
                result?.onFailure { throwable ->
                    ErrorReporter.reportThrowable(
                        this@DetailActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                        "detail", "toggle-favorite", throwable,
                        mapOf("kind" to kind.name),
                    )
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@DetailActivity, ErrorReporter.TYPE_FAVORITES_ERROR,
                    "detail", "toggle-favorite", throwable,
                    mapOf("kind" to kind.name),
                )
            }
        }
        isFavorite = !isFavorite
        btnFav.setText(if (isFavorite) R.string.in_favs else R.string.add_fav)
        toast(if (isFavorite) R.string.fav_added else R.string.fav_removed)
    }

    /** Tiny label/value grid adapter (prototype .info-grid cells). */
    private class GridAdapter(
        private val cells: List<Pair<String, String>>,
    ) : RecyclerView.Adapter<GridAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val label: TextView = view.findViewById(R.id.gridLabel)
            val value: TextView = view.findViewById(R.id.gridValue)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(
                android.view.LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_grid_cell, parent, false),
            )

        override fun getItemCount(): Int = cells.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.label.text = cells[position].first
            holder.value.text = cells[position].second
        }
    }
}
