package com.aurumtv.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import com.aurumtv.app.report.ErrorReporter

/**
 * Read access for the UI — packages, channels, movies, series,
 * favorites, continue-watching, recently-watched + global search.
 * Written from the `content-lists` skill (the READ link of the
 * profile → parse → save → read → display chain) and the
 * `local-database` skill §5 (paged reads).
 *
 * Rules applied here:
 *  - No `dao.all()` anywhere — every read is paged (page of 200,
 *    sliding window max 3 pages in the UI) or counted (content-lists §7).
 *  - Counters come from COUNT(*), never from the profile snapshot
 *    (content-lists §2.1 — the snapshot is a number written at import
 *    time; the tables are the truth).
 *  - Search queries the STORE and renders as a sibling overlay, cap 200
 *    (data-layer-footguns: search-over-a-paged-list-queries-the-source).
 *    LIKE wildcards are escaped one layer above the query.
 *  - Packages come from `packages` rows, not inferred from content
 *    rows (content-lists §2.3 step 3) — so a package shows even when a
 *    `packageId` is broken; a content row whose package is missing
 *    still loads, under «Toutes» (local-database §2.2).
 *  - Only ENABLED profiles with a successful verified import
 *    contribute. Unverified rows from a failed import are kept for
 *    re-import but never presented as a complete library. Profiles
 *    exist but none enabled/verified → the screens show «Aucun
 *    profil actif», never silence (content-lists §6).
 *  - Every `load()` is wrapped in try/catch by the caller — on DB
 *    failure the empty state + short French toast, never a crash.
 *
 * Local-first (offline-first skill, adapted): the DB is the source of
 * truth; reads are cache-first by construction — there is no network
 * read path here at all.
 *
 * Repository shape (awesome-android-data-layer / repository-flow-conventions):
 * local reads are suspend functions and cold Flows; the UI collects
 * them and never touches a DAO.
 */
class ContentStore(private val db: AppDatabase) {

    companion object {
        /** Paging window: page of 200 rows (local-database §5.1). */
        const val PAGE_SIZE: Int = 200

        /** Search cap (local-database §5.2). */
        const val SEARCH_CAP: Int = 200

        /** Episodes per series cap (content-lists §7). */
        const val MAX_EPISODES_PER_SERIES: Int = 2000

        /** Defensive favorites cap (local-database §2.4). */
        const val MAX_FAVORITES: Int = 500

        /** «Toutes» — the merged view; never a package row. */
        const val ALL_PACKAGES_ID: String = "__toutes__"

        /** Escape LIKE wildcards (`%`, `_`, `\`) — the escaping belongs
         * one layer above the query (data-layer-footguns). */
        fun escapeLike(input: String): String =
            input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

        /** Parses the stored JSON array of stable ids. Dead ids are pruned
         * at build time by the caller (≤ 1000 ids, chunked 500). */
        fun parseOrderedIds(json: String): List<String> {
            val trimmed = json.trim()
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return emptyList()
            return inner.split(",").mapNotNull { token ->
                token.trim().removeSurrounding("\"").takeIf { it.isNotEmpty() }
            }
        }

        fun orderedIdsToJson(ids: List<String>): String =
            ids.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
    }

    private val catalog get() = db.catalogDao()
    private val profiles get() = db.profileDao()

    /** Ids of enabled, verified profiles — the only profiles that
     * contribute content to any screen. */
    suspend fun enabledProfileIds(): List<String> =
        profiles.sources().filter { SplashRouting.isVerifiedActive(it) }.map { it.id }

    /**
     * Technique 111 (owner decision): delete a proven dead source.
     * Exact URL match only, content rows only — never profiles,
     * packages, or any other source.
     */
    suspend fun deleteDeadSource(url: String): Int =
        catalog.deleteChannelsByUrl(url) +
            catalog.deleteMoviesByUrl(url) +
            catalog.deleteEpisodesByUrl(url)

    /** Verified stored rows only (splash/content visibility): rows
     * belonging to a profile whose import never succeeded do not
     * count as a library. */
    suspend fun storedRowCount(): Int {
        var total = 0
        for (profileId in enabledProfileIds()) {
            total += catalog.countChannelsByProfile(profileId) +
                catalog.countMoviesByProfile(profileId) +
                catalog.countSeriesByProfile(profileId)
        }
        return total
    }

    /** Observable profile list for the Profile screen (≤ 10 rows). */
    fun observeProfiles(): Flow<List<ProfileEntity>> = profiles.observeSources()

    // ------------------------------------------------------------------
    // Packages
    // ------------------------------------------------------------------

    /** Merged packages of one kind across the enabled profiles.
     * Duplicate package names across profiles merge into one row;
     * «Toutes» comes first and never depends on the package table. */
    suspend fun mergedPackages(kind: M3uParser.ContentKind): List<PackageEntity> {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return emptyList()
        val rows = catalog.packagesByProfiles(ids, kind.dbValue)
        return rows
            .groupBy { it.name }
            .map { (_, group) -> group.first() }
            .sortedBy { it.name }
    }

    suspend fun countPackages(profileId: String, kind: M3uParser.ContentKind): Int =
        catalog.countPackagesByProfileAndKind(profileId, kind.dbValue)

    suspend fun packageById(id: String): PackageEntity? = catalog.packageById(id)

    // ------------------------------------------------------------------
    // Paged content reads (the 12 paging queries, local-database §5.2)
    // ------------------------------------------------------------------

    suspend fun channelsByPackage(
        packageId: String, page: Int,
    ): List<ChannelEntity> {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return emptyList()
        return if (packageId == ALL_PACKAGES_ID) {
            catalog.channelsByProfilesPaged(ids, PAGE_SIZE, page * PAGE_SIZE)
        } else {
            catalog.channelsByPackagePaged(ids, packageId, PAGE_SIZE, page * PAGE_SIZE)
        }
    }

    suspend fun countChannelsByPackage(packageId: String): Int {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return 0
        return if (packageId == ALL_PACKAGES_ID) catalog.countChannelsByProfiles(ids)
        else catalog.countChannelsByPackage(ids, packageId)
    }

    suspend fun moviesByPackage(packageId: String, page: Int): List<MovieEntity> {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return emptyList()
        return if (packageId == ALL_PACKAGES_ID) {
            catalog.moviesByProfilesPaged(ids, PAGE_SIZE, page * PAGE_SIZE)
        } else {
            catalog.moviesByPackagePaged(ids, packageId, PAGE_SIZE, page * PAGE_SIZE)
        }
    }

    suspend fun countMoviesByPackage(packageId: String): Int {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return 0
        return if (packageId == ALL_PACKAGES_ID) catalog.countMoviesByProfiles(ids)
        else catalog.countMoviesByPackage(ids, packageId)
    }

    suspend fun seriesByPackage(packageId: String, page: Int): List<SeriesEntity> {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return emptyList()
        return if (packageId == ALL_PACKAGES_ID) {
            catalog.seriesByProfilesPaged(ids, PAGE_SIZE, page * PAGE_SIZE)
        } else {
            catalog.seriesByPackagePaged(ids, packageId, PAGE_SIZE, page * PAGE_SIZE)
        }
    }

    suspend fun countSeriesByPackage(packageId: String): Int {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return 0
        return if (packageId == ALL_PACKAGES_ID) catalog.countSeriesByProfiles(ids)
        else catalog.countSeriesByPackage(ids, packageId)
    }

    /** Episodes read straight from `series` rows — no in-memory episode
     * grouping (content-lists §2.3 step 8). */
    suspend fun episodesOf(seriesId: String, page: Int): List<EpisodeEntity> {
        val limit = PAGE_SIZE.coerceAtMost(MAX_EPISODES_PER_SERIES)
        return catalog.episodesBySeriesPaged(seriesId, limit, page * PAGE_SIZE)
    }

    suspend fun countEpisodes(seriesId: String): Int =
        catalog.countEpisodesBySeries(seriesId).coerceAtMost(MAX_EPISODES_PER_SERIES)

    suspend fun channelById(id: String): ChannelEntity? = catalog.channelById(id)

    /** Same channel from another enabled profile, for L3 failover. */
    suspend fun alternateChannelUrl(channelId: String, allowLocked: Boolean): String? {
        val current = catalog.channelById(channelId) ?: return null
        return catalog.alternateChannelUrl(
            currentId = current.id,
            currentProfileId = current.profileId,
            currentUrl = current.url,
            tvgId = current.tvgId?.trim()?.lowercase().orEmpty(),
            name = current.name.trim().lowercase(),
            allowLocked = allowLocked,
        )?.takeIf { it.isNotBlank() && it != current.url }
    }
    suspend fun movieById(id: String): MovieEntity? = catalog.movieById(id)
    suspend fun seriesById(id: String): SeriesEntity? = catalog.seriesById(id)

    // ------------------------------------------------------------------
    // Search — global over enabled profiles, cap 200
    // ------------------------------------------------------------------

    data class SearchResults(
        val channels: List<ChannelEntity>,
        val movies: List<MovieEntity>,
        val series: List<SeriesEntity>,
    )

    /** Global search across all three types (one query per type, cap 200
     * each). Empty query returns empty results — the caller shows
     * «Continue watching» / «Recently watched» instead. */
    suspend fun search(query: String): SearchResults {
        val q = query.trim()
        if (q.length < 2) return SearchResults(emptyList(), emptyList(), emptyList())
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return SearchResults(emptyList(), emptyList(), emptyList())
        val pattern = "%${escapeLike(q)}%"
        return SearchResults(
            channels = catalog.searchChannelsPaged(ids, pattern),
            movies = catalog.searchMoviesPaged(ids, pattern),
            series = catalog.searchSeriesPaged(ids, pattern),
        )
    }

    // ------------------------------------------------------------------
    // Favorites (source of truth: `favorites` table, local-database §2.4)
    // ------------------------------------------------------------------

    suspend fun favorites(kind: M3uParser.ContentKind): List<FavoriteEntity> {
        val ids = enabledProfileIds()
        if (ids.isEmpty()) return emptyList()
        return db.favoriteDao().favoritesByProfilesAndKind(ids, kind.dbValue)
    }

    /** One transaction: one row insert/delete in `favorites` plus the
     * mirror update — never rebuild the whole favourites list to
     * toggle one star (§2.4). Above the 500 cap, refuse — never
     * silently drop the oldest. */
    suspend fun toggleFavorite(
        profileId: String,
        kind: M3uParser.ContentKind,
        contentKey: String,
    ): Result<Boolean> {
        val favDao = db.favoriteDao()
        val id = StableIds.favoriteId(profileId, kind.dbValue, contentKey)
        return try {
            db.withTransaction {
                val existing = favDao.byId(id)
                if (existing != null) {
                    favDao.deleteById(id)
                    setFavoriteMirror(kind, contentKey, false)
                    Result.success(false)
                } else {
                    if (favDao.countFavorites() >= MAX_FAVORITES) {
                        return@withTransaction Result.failure<Boolean>(
                            IllegalStateException("Nombre maximum de favoris atteint (500)"),
                        )
                    }
                    favDao.insert(
                        FavoriteEntity(
                            id = id,
                            profileId = profileId,
                            kind = kind.dbValue,
                            contentKey = contentKey,
                            addedAt = System.currentTimeMillis(),
                        ),
                    )
                    setFavoriteMirror(kind, contentKey, true)
                    Result.success(true)
                }
            }
        } catch (t: Throwable) {
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_FAVORITES_ERROR, "favorites", "toggle-favorite", t,
                mapOf("kind" to kind.name),
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }

    private suspend fun setFavoriteMirror(kind: M3uParser.ContentKind, contentKey: String, value: Boolean) {
        when (kind) {
            M3uParser.ContentKind.CHANNEL -> catalog.setChannelFavorite(contentKey, value)
            M3uParser.ContentKind.FILM -> catalog.setMovieFavorite(contentKey, value)
            M3uParser.ContentKind.SERIES -> catalog.setSeriesFavorite(contentKey, value)
        }
    }

    suspend fun isFavorite(profileId: String, kind: M3uParser.ContentKind, contentKey: String): Boolean =
        db.favoriteDao().byId(StableIds.favoriteId(profileId, kind.dbValue, contentKey)) != null

    // ------------------------------------------------------------------
    // Continue watching / recently watched (watch_history)
    // ------------------------------------------------------------------

    data class ResumeItem(
        val kind: String,
        val contentKey: String,
        val positionMs: Long,
        val durationMs: Long,
        val updatedAt: Long,
    )

    suspend fun continueWatching(limit: Int = 20): List<ResumeItem> =
        db.historyDao().continueWatching(limit).map {
            ResumeItem(it.kind, it.contentKey, it.positionMs, it.durationMs, it.updatedAt)
        }

    suspend fun recentlyWatched(limit: Int = 20): List<ResumeItem> =
        db.historyDao().recentlyWatched(limit).map {
            ResumeItem(it.kind, it.contentKey, it.positionMs, it.durationMs, it.updatedAt)
        }

    /** Update in place, never append unboundedly (local-database §2.1). */
    suspend fun savePosition(
        profileId: String,
        kind: String,
        contentKey: String,
        positionMs: Long,
        durationMs: Long,
    ) {
        db.historyDao().upsert(
            WatchHistoryEntity(
                id = StableIds.historyId(profileId, kind, contentKey),
                profileId = profileId,
                kind = kind,
                contentKey = contentKey,
                positionMs = positionMs,
                durationMs = durationMs,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Hidden items + user order (management reads — playlist-management)
    // ------------------------------------------------------------------

    suspend fun hiddenItems(profileId: String, kind: String): List<HiddenItemEntity> =
        db.managementDao().hiddenByProfileAndKind(profileId, kind)

    suspend fun userOrder(profileId: String, kind: String, parentKey: String): List<String> {
        val row = db.managementDao().userOrderById(StableIds.userOrderId(profileId, kind, parentKey))
            ?: return emptyList()
        return parseOrderedIds(row.orderedIds)
    }

    // ------------------------------------------------------------------
    // Profile-screen load (profile-lifecycle §9.1 — the only load path)
    // ------------------------------------------------------------------

    data class ProfileCard(
        val profile: ProfileEntity,
        val channelPackages: Int,
        val moviePackages: Int,
        val seriesPackages: Int,
    )

    /** `sources()` (≤ 10 rows) + one COUNT(*) per profile per kind —
     * numbers only, no entities built. Wrapped in try/catch by the
     * caller: on DB failure, empty state + short French toast, never crash. */
    suspend fun loadProfileCards(): List<ProfileCard> {
        val profilesList = profiles.sources()
        return profilesList.map { p ->
            ProfileCard(
                profile = p,
                channelPackages = catalog.countPackagesByProfileAndKind(p.id, M3uParser.ContentKind.CHANNEL.dbValue),
                moviePackages = catalog.countPackagesByProfileAndKind(p.id, M3uParser.ContentKind.FILM.dbValue) +
                    catalog.countPackagesByProfileAndKind(p.id, M3uParser.ContentKind.LEGACY_FILM_ALIAS), // legacy alias
                seriesPackages = catalog.countPackagesByProfileAndKind(p.id, M3uParser.ContentKind.SERIES.dbValue),
            )
        }
    }
}
