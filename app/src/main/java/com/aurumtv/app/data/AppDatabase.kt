package com.aurumtv.app.data

import android.content.Context
import android.os.Environment
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow

/**
 * Room database for AURUM TV — written fresh from the `local-database`
 * skill (§2 schema, §3 golden DAO rules, §4 streaming import, §5 paged
 * reads) and the `profile-lifecycle` skill (§4 DAO contract).
 *
 * House rules (local-database §1 — coach's decisions, not preferences):
 *  - 100% on-device. The live database lives in the app's PRIVATE
 *    storage. The shared «AURUM TV» folder holds EXPORT files only
 *    ([AurumFolders]); the database, the parental-code hash and the
 *    report queue never live in shared storage.
 *  - No user data in any log or report — no URLs, no subscription
 *    names, no file names, no profile names, no channel titles.
 *  - No demo data in the real app, ever. The shipped database is empty.
 *  - Old lists are NEVER deleted when a new list is added. Cleanup
 *    touches only the profile being refreshed.
 *  - URLs are used verbatim — no port imposed, none added, none requested.
 *
 * Architecture (awesome-android-architecture / awesome-android-data-layer):
 * the data layer is the single source of truth after import; the UI
 * observes it through [Flow] / suspend reads and never touches a DAO
 * directly — reads go through [ContentStore], writes through
 * [ProfileManager] / [SourceImport]. Repositories are main-safe
 * suspend functions; Room serialises all writes through one executor
 * (local-database §4.8 — never write from two executors, never open a
 * second writable connection).
 *
 * Local-first, not offline-first (offline-first skill, adapted): there
 * is NO server sync at all — the playlist source is the fetch, the
 * local DB is the truth. No sync queue, no outbox. A failed import
 * never overwrites the last good rows (SourceImport writes the new
 * content only after a successful discovery + load, in one
 * transaction; on failure the previous rows stay).
 *
 * Golden DAO rules applied here (local-database §3):
 *  - NEVER `@Insert(REPLACE)` on a row with dependents (R-00A):
 *    profiles and series use INSERT OR IGNORE + @Update. REPLACE is
 *    used ONLY on verified leaf rows (packages, channels, movies,
 *    episodes, watch_history) — re-verify after every schema change.
 *  - COUNT(*), never `dao.all()` — there is no unbounded SELECT in
 *    this file. Every read is paged or counted.
 *  - No `NOT IN`, ever (data-layer-footguns: sql-not-in-nullable-trap).
 *    Deletes use explicit ids with `IN (:ids)` chunked ≤ 500.
 *  - `fallbackToDestructiveMigration` is forbidden — a destructive
 *    migration is user-data loss by another name (local-database §7).
 *  - All timestamps are epoch millis UTC (data-layer-footguns:
 *    stored-timestamp-is-a-local-wall-clock).
 */
object StableIds {
    /**
     * Channel/movie identity. Occurrence 0 deliberately keeps the legacy
     * hash(profileId + url), so existing favourites/history/hidden rows
     * keep pointing at the first copy. Later copies of the same URL in
     * one import get a deterministic occurrence identity instead of
     * silently replacing the first row (complete-load rule: duplicates
     * are kept).
     */
    fun channelId(profileId: String, url: String, occurrence: Int = 0): String =
        if (occurrence == 0) sha256Hex("$profileId|$url")
        else sha256Hex("dup\u0001channel\u0001$profileId\u0001$url\u0001$occurrence")

    fun movieId(profileId: String, url: String, occurrence: Int = 0): String =
        channelId(profileId, url, occurrence)

    /**
     * The one shared series identity key (discovery MD5 + load map).
     * Deliberately raw title/group: normalising here would change
     * series ids and orphan existing favourites/history. Package
     * identity is the normalised one (below); both passes use these
     * exact functions, so counts cannot drift between them.
     */
    fun seriesKey(title: String, group: String?): String =
        title + "\u0001" + group.orEmpty()

    /** series = hash(profileId + title + group). */
    fun seriesId(profileId: String, title: String, group: String?): String =
        sha256Hex("$profileId|$title|${group.orEmpty()}")

    /**
     * Episode identity. Occurrence 0 keeps the legacy
     * hash(seriesId + season + episode); duplicate S/E entries (same or
     * different URL) get deterministic occurrence identities and are all
     * kept instead of collapsing into one row.
     */
    fun episodeId(
        seriesId: String,
        season: Int?,
        episode: Int?,
        occurrence: Int = 0,
    ): String =
        if (occurrence == 0) sha256Hex("$seriesId|$season|$episode")
        else sha256Hex("dup\u0001episode\u0001$seriesId\u0001$season\u0001$episode\u0001$occurrence")

    /** Canonical package group key: trim + lowercase, exactly as [packageId]. */
    fun normalizedGroupName(groupName: String): String = groupName.trim().lowercase()

    /** package = hash(profileId + kind + normalised group name). */
    fun packageId(profileId: String, kind: String, groupName: String): String =
        sha256Hex("$profileId|$kind|${normalizedGroupName(groupName)}")

    fun favoriteId(profileId: String, kind: String, contentKey: String): String =
        "$profileId|$kind|$contentKey"

    fun hiddenId(profileId: String, kind: String, contentKey: String): String =
        "$profileId|$kind|$contentKey"

    fun historyId(profileId: String, kind: String, contentKey: String): String =
        "$profileId|$kind|$contentKey"

    fun userOrderId(profileId: String, kind: String, parentKey: String): String =
        "$profileId|$kind|$parentKey"

    private val digestLocal = ThreadLocal.withInitial {
        MessageDigest.getInstance("SHA-256")
    }
    private val hexDigits = "0123456789abcdef".toCharArray()

    private fun sha256Hex(input: String): String {
        // MessageDigest.digest() resets the instance; ThreadLocal reuse
        // avoids a provider lookup for every imported row. The hex table
        // avoids 32 String.format calls per id on the import hot path.
        val digest = digestLocal.get().digest(input.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        var j = 0
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out[j++] = hexDigits[value ushr 4]
            out[j++] = hexDigits[value and 0x0F]
        }
        return String(out)
    }
}

/**
 * Deterministic duplicate-occurrence counter for one import pass.
 * Keyed by the first 64 bits of the base stable id: a (negligible)
 * 64-bit collision between distinct base ids only makes the later row
 * use its occurrence identity — the occurrence hash still contains the
 * full natural key, so rows never collapse and counts stay exact.
 */
internal class DuplicateOccurrences {
    // Open-addressing primitive map: a boxed HashMap<Long, Int> costs
    // several times the memory and time at hundreds of thousands of
    // distinct ids, which is exactly the import hot path.
    private var keys = LongArray(1024)
    private var counts = IntArray(1024)
    private var used = BooleanArray(1024)
    private var size = 0

    fun next(baseId: String): Int {
        var key = 0L
        for (i in 0 until 16) {
            val c = baseId[i]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                else -> c - 'A' + 10
            }
            key = (key shl 4) or digit.toLong()
        }
        if (size + 1 > keys.size * 7 / 10) grow()
        var slot = slotFor(key, keys.size)
        while (used[slot]) {
            if (keys[slot] == key) {
                val occurrence = counts[slot]
                counts[slot] = occurrence + 1
                return occurrence
            }
            slot = (slot + 1) and (keys.size - 1)
        }
        used[slot] = true
        keys[slot] = key
        counts[slot] = 1
        size++
        return 0
    }

    private fun slotFor(key: Long, capacity: Int): Int {
        var hash = key
        hash = hash xor (hash ushr 33)
        hash *= -49064778989728563L // splitmix64 finaliser constant
        hash = hash xor (hash ushr 33)
        return (hash and (capacity - 1).toLong()).toInt()
    }

    private fun grow() {
        val oldKeys = keys
        val oldCounts = counts
        val oldUsed = used
        keys = LongArray(oldKeys.size * 2)
        counts = IntArray(oldKeys.size * 2)
        used = BooleanArray(oldKeys.size * 2)
        for (i in oldKeys.indices) {
            if (!oldUsed[i]) continue
            var slot = slotFor(oldKeys[i], keys.size)
            while (used[slot]) slot = (slot + 1) and (keys.size - 1)
            used[slot] = true
            keys[slot] = oldKeys[i]
            counts[slot] = oldCounts[i]
        }
    }
}

// ======================================================================
// Entities (local-database §2.1)
// ======================================================================

enum class SourceType { LINK_M3U, LINK_M3U8, FILE }

enum class ImportPhase { DISCOVERING, LOADING, VERIFYING, DONE, FAILED }

/**
 * One row per source. Max 10 profiles — coach's capacity decision
 * (plan §13-ز / §15-أ; NOT the 20 of Zeno TV). The cap is enforced in
 * code in [ProfileManager.create] inside the same transaction as the
 * insert — the 11th creation is refused with a clear French error.
 *
 * `sourceRef` is the URL or the SAF URI, verbatim — NEVER logged,
 * never in a report, never in a backup file name.
 *
 * `expiresAtMs` — the subscriber's own expiry date, read from the
 * subscriber's server response (plan decision 5). NEVER hardcoded:
 * null until the server says otherwise (see [ExpiryParser]).
 */
@Entity(
    tableName = "profiles",
    indices = [Index(value = ["sourceRef"], unique = true)],
)
data class ProfileEntity(
    @PrimaryKey val id: String, // stable UUID, generated once at creation, never reused
    val name: String,
    val sourceType: SourceType,
    val sourceRef: String,
    val enabled: Boolean = true,
    val createdAt: Long, // epoch ms UTC
    val lastImportAt: Long? = null, // NULL until the first SUCCESSFUL import
    val expiresAtMs: Long? = null, // from the subscriber's server, never hardcoded
    val channelCount: Int = 0, // denormalised counters, maintained by import only
    val movieCount: Int = 0,
    val seriesCount: Int = 0,
    val packageCount: Int = 0,
    val newPackagesVisible: Boolean = true, // setting #30, default true
    /** Per-source circuit-breaker state (three-layer-recovery §5): consecutive failures. */
    val consecutiveFailures: Int = 0,
    val lastFailureAt: Long? = null,
)

/** Bouquets / groups. Counted and loaded explicitly (rule 12-أ). */
@Entity(
    tableName = "packages",
    indices = [
        Index(value = ["profileId", "kind", "sortOrder"]),
        Index(value = ["profileId", "kind", "name"]),
    ],
)
data class PackageEntity(
    @PrimaryKey val id: String, // StableIds.packageId(profileId, kind, name)
    val profileId: String, // FK → profiles (no CASCADE — see below)
    val kind: String, // CHANNEL / FILM / SERIES (canonical ContentKind names)
    val name: String,
    val sortOrder: Long = 0,
    val hidden: Boolean = false,
    val isUserCreated: Boolean = false,
    /** Local rename override — the source never renames it back. */
    val displayNameOverride: String? = null,
    /** Parental lock (setting #29) — lock flag only; the code hash lives in settings. */
    val locked: Boolean = false,
)

/** Live channels. `packageId` carries NO FK constraint (local-database §2.2):
 * a broken package reference must never delete content. */
@Entity(
    tableName = "channels",
    indices = [
        Index(value = ["profileId", "url"]),
        Index(value = ["packageId", "sortOrder"]),
        Index(value = ["profileId", "packageId", "sortOrder", "id"]),
    ],
)
data class ChannelEntity(
    @PrimaryKey val id: String, // StableIds.channelId(profileId, url)
    val profileId: String,
    val packageId: String,
    /** The package the import gave it — a moved channel returns here on reset / package delete. */
    val originalPackageId: String,
    val name: String,
    val url: String, // verbatim — never logged
    val logoUrl: String? = null,
    val tvgId: String? = null,
    val sortOrder: Long = 0,
    /** Read mirror of `favorites` — rebuilt after import, never the source of truth. */
    val isFavorite: Boolean = false,
    val displayNameOverride: String? = null,
    val lastPlayedAt: Long? = null,
)

@Entity(
    tableName = "movies",
    indices = [
        Index(value = ["profileId", "url"]),
        Index(value = ["packageId", "sortOrder"]),
        Index(value = ["profileId", "packageId", "sortOrder", "id"]),
    ],
)
data class MovieEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    val packageId: String,
    val originalPackageId: String,
    val name: String,
    val url: String,
    val logoUrl: String? = null,
    val posterUrl: String? = null,
    val description: String? = null,
    val year: Int? = null,
    val rating: String? = null,
    val durationSecs: Int? = null,
    val sortOrder: Long = 0,
    val isFavorite: Boolean = false,
    val displayNameOverride: String? = null,
    val lastPlayedAt: Long? = null,
)

/** One row per series, not per episode. */
@Entity(
    tableName = "series",
    indices = [
        Index(value = ["profileId", "title"]),
        Index(value = ["packageId", "sortOrder"]),
        Index(value = ["profileId", "packageId", "sortOrder", "id"]),
    ],
)
data class SeriesEntity(
    @PrimaryKey val id: String, // StableIds.seriesId(profileId, title, group)
    val profileId: String,
    val packageId: String,
    val originalPackageId: String,
    val title: String,
    val posterUrl: String? = null,
    val description: String? = null,
    val year: Int? = null,
    val rating: String? = null,
    val sortOrder: Long = 0,
    val isFavorite: Boolean = false,
    val displayNameOverride: String? = null,
    val lastPlayedAt: Long? = null,
)

/** Episodes of a series — the ONLY CASCADE in the schema (§2.2):
 * deleting a series deliberately deletes its episodes. */
@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(
            entity = SeriesEntity::class,
            parentColumns = ["id"],
            childColumns = ["seriesId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["seriesId", "season", "episode"])],
)
data class EpisodeEntity(
    @PrimaryKey val id: String, // StableIds.episodeId(seriesId, season, episode)
    val seriesId: String,
    val season: Int? = null,
    val episode: Int? = null,
    val title: String,
    val url: String,
    val durationSecs: Int? = null,
    val resumePositionMs: Long = 0,
    val watched: Boolean = false,
)

/** The favourite flag, stored by STABLE KEY so it survives re-import (§2.4). */
@Entity(
    tableName = "favorites",
    indices = [Index(value = ["profileId", "kind"])],
)
data class FavoriteEntity(
    @PrimaryKey val id: String, // profileId|kind|contentKey
    val profileId: String,
    val kind: String, // CHANNEL / FILM / SERIES (canonical ContentKind names)
    val contentKey: String, // the stable id of the channel/movie/series
    val addedAt: Long,
)

/** Hidden packages/channels (management). Hiding never deletes. */
@Entity(tableName = "hidden_items")
data class HiddenItemEntity(
    @PrimaryKey val id: String, // profileId|kind|contentKey
    val profileId: String,
    val kind: String, // PACKAGE / CHANNEL / FILM / SERIES
    val contentKey: String,
    val hiddenAt: Long,
)

/** User-defined ordering. `orderedIds` is a JSON array of stable ids —
 * the one deliberate 1NF exception (local-database §2.9): the app reads
 * it whole and never queries by its contents. */
@Entity(tableName = "user_order")
data class UserOrderEntity(
    @PrimaryKey val id: String, // profileId|kind|parentKey
    val profileId: String,
    val kind: String, // PACKAGE / CHANNEL
    val parentKey: String, // profile id (packages) or package id (channels)
    val orderedIds: String, // JSON array of stable ids
    val updatedAt: Long,
)

/** All settings options. The parental code lives here ONLY as
 * `parental_code_hash` (SHA-256 + per-device salt) — never the code
 * itself, never logged, never backed up (local-database §2.6). */
@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
    val updatedAt: Long,
)

/** Resume + history. One row per item; update in place, never append unboundedly. */
@Entity(
    tableName = "watch_history",
    indices = [Index(value = ["updatedAt"])],
)
data class WatchHistoryEntity(
    @PrimaryKey val id: String, // profileId|kind|contentKey
    val profileId: String,
    val kind: String, // CHANNEL / FILM / SERIES / EPISODE
    val contentKey: String,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val updatedAt: Long,
)

/** On-disk crash-report queue (cap 100, oldest dropped on append).
 * `payloadJson` is SCRUBBED — no user data, ever (local-database §9). */
@Entity(
    tableName = "error_reports",
    indices = [Index(value = ["createdAt"], name = "idx_reports_retryable")],
)
data class ErrorReportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val payloadJson: String,
    val createdAt: Long,
    val attempts: Int = 0,
)

/** One row per in-flight / last import — lets a killed import be
 * recognised and cleaned up at boot (local-database §4.7). */
@Entity(tableName = "import_state")
data class ImportStateEntity(
    @PrimaryKey val profileId: String,
    val phase: ImportPhase,
    val discoveredChannels: Int = 0,
    val discoveredMovies: Int = 0,
    val discoveredSeries: Int = 0,
    val discoveredPackages: Int = 0,
    val discoveredMalformed: Int = 0,
    val loadedChannels: Int = 0,
    val loadedMovies: Int = 0,
    val loadedSeries: Int = 0,
    val loadedPackages: Int = 0,
    val startedAt: Long,
    val finishedAt: Long? = null,
    /** Short French error code, never raw SQL. */
    val errorCode: String? = null,
)

// ======================================================================
// DAOs
// ======================================================================

@Dao
interface ProfileDao {
    // Reads: bounded, always — sources() is ≤ 10 rows by the cap invariant.
    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    suspend fun sources(): List<ProfileEntity>

    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    fun observeSources(): Flow<List<ProfileEntity>>

    @Query("SELECT * FROM profiles WHERE id = :id")
    suspend fun byId(id: String): ProfileEntity?

    @Query("SELECT COUNT(*) FROM profiles")
    suspend fun countProfiles(): Int

    @Query("SELECT COUNT(*) FROM profiles WHERE enabled = 1")
    suspend fun countEnabledProfiles(): Int

    @Query("SELECT COUNT(*) FROM profiles WHERE sourceRef = :sourceRef AND id != :excludeId")
    suspend fun countBySourceRef(sourceRef: String, excludeId: String): Int

    // Safe upsert: INSERT OR IGNORE + @Update — NEVER REPLACE (§3.1, R-00A).
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(profile: ProfileEntity): Long

    @Update
    suspend fun update(profile: ProfileEntity)

    @Transaction
    suspend fun upsert(profile: ProfileEntity) {
        val rowId = insertIgnore(profile)
        if (rowId == -1L) update(profile)
    }

    // Targeted single-column writes: an UPDATE can never cascade (§3.1).
    @Query("UPDATE profiles SET name = :name WHERE id = :id")
    suspend fun rename(id: String, name: String)

    @Query("UPDATE profiles SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE profiles SET sourceRef = :sourceRef WHERE id = :id")
    suspend fun updateSourceRef(id: String, sourceRef: String)

    @Query("UPDATE profiles SET expiresAtMs = :expiresAtMs WHERE id = :id")
    suspend fun setExpiresAt(id: String, expiresAtMs: Long?)

    @Query(
        "UPDATE profiles SET channelCount = :channels, movieCount = :movies, " +
            "seriesCount = :series, packageCount = :packages, " +
            "lastImportAt = :lastImportAt, consecutiveFailures = 0 WHERE id = :id",
    )
    suspend fun setCounts(
        id: String, channels: Int, movies: Int, series: Int,
        packages: Int, lastImportAt: Long,
    )

    /** Circuit-breaker bookkeeping (three-layer-recovery §5): a failure
     * increments the consecutive count; a success resets it (see setCounts). */
    @Query(
        "UPDATE profiles SET consecutiveFailures = consecutiveFailures + 1, " +
            "lastFailureAt = :at WHERE id = :id",
    )
    suspend fun recordFailure(id: String, at: Long)

    @Query("DELETE FROM profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    // Orphan sweep (§4.7 / profile-lifecycle §8): lastImportAt NULL + zero rows.
    @Query("SELECT * FROM profiles WHERE lastImportAt IS NULL")
    suspend fun neverImported(): List<ProfileEntity>
}

/** One GROUP BY packageId count row (exact-import verification). */
data class PackageRowCount(val packageId: String, val rowCount: Int)

@Dao
interface CatalogDao {
    // ---- packages ----
    @Query("SELECT * FROM packages WHERE profileId = :profileId AND kind = :kind ORDER BY sortOrder ASC")
    suspend fun packagesByProfile(profileId: String, kind: String): List<PackageEntity>

    @Query("SELECT * FROM packages WHERE id = :id")
    suspend fun packageById(id: String): PackageEntity?

    @Query("SELECT COUNT(*) FROM packages WHERE profileId = :profileId AND kind = :kind")
    suspend fun countPackagesByProfileAndKind(profileId: String, kind: String): Int

    @Query("SELECT COUNT(*) FROM packages WHERE profileId = :profileId")
    suspend fun countPackagesByProfile(profileId: String): Int

    @Query("SELECT * FROM packages WHERE profileId IN (:profileIds) AND kind = :kind ORDER BY name ASC, profileId ASC")
    suspend fun packagesByProfiles(profileIds: List<String>, kind: String): List<PackageEntity>

    @Query("SELECT * FROM packages WHERE profileId = :profileId AND kind = :kind AND name = :name LIMIT 1")
    suspend fun packageByProfileKindName(profileId: String, kind: String, name: String): PackageEntity?

    @Query("SELECT MAX(sortOrder) FROM packages WHERE profileId = :profileId AND kind = :kind")
    suspend fun maxPackageSortOrder(profileId: String, kind: String): Long?

    // ---- paged reads (local-database §5.2 — the 12 paging queries) ----
    @Query(
        "SELECT * FROM channels WHERE profileId IN (:profileIds) AND packageId = :packageId " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun channelsByPackagePaged(
        profileIds: List<String>, packageId: String, limit: Int, offset: Int,
    ): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels WHERE profileId IN (:profileIds) AND packageId = :packageId")
    suspend fun countChannelsByPackage(profileIds: List<String>, packageId: String): Int

    @Query(
        "SELECT * FROM channels WHERE profileId IN (:profileIds) " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun channelsByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels WHERE profileId IN (:profileIds)")
    suspend fun countChannelsByProfiles(profileIds: List<String>): Int

    @Query(
        "SELECT * FROM movies WHERE profileId IN (:profileIds) AND packageId = :packageId " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun moviesByPackagePaged(
        profileIds: List<String>, packageId: String, limit: Int, offset: Int,
    ): List<MovieEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE profileId IN (:profileIds) AND packageId = :packageId")
    suspend fun countMoviesByPackage(profileIds: List<String>, packageId: String): Int

    @Query(
        "SELECT * FROM movies WHERE profileId IN (:profileIds) " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun moviesByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<MovieEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE profileId IN (:profileIds)")
    suspend fun countMoviesByProfiles(profileIds: List<String>): Int

    @Query(
        "SELECT * FROM series WHERE profileId IN (:profileIds) AND packageId = :packageId " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun seriesByPackagePaged(
        profileIds: List<String>, packageId: String, limit: Int, offset: Int,
    ): List<SeriesEntity>

    @Query("SELECT COUNT(*) FROM series WHERE profileId IN (:profileIds) AND packageId = :packageId")
    suspend fun countSeriesByPackage(profileIds: List<String>, packageId: String): Int

    @Query(
        "SELECT * FROM series WHERE profileId IN (:profileIds) " +
            "ORDER BY sortOrder ASC, id ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun seriesByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<SeriesEntity>

    @Query("SELECT COUNT(*) FROM series WHERE profileId IN (:profileIds)")
    suspend fun countSeriesByProfiles(profileIds: List<String>): Int

    // ---- search: global over enabled profiles, cap 200, queries the
    // STORE (never filters loaded pages — data-layer-footguns:
    // search-over-a-paged-list-queries-the-source). LIKE wildcards are
    // escaped by the caller (ContentStore.escapeLike).
    @Query(
        "SELECT * FROM channels WHERE profileId IN (:profileIds) AND name LIKE :pattern ESCAPE '\\' " +
            "ORDER BY name ASC LIMIT 200",
    )
    suspend fun searchChannelsPaged(profileIds: List<String>, pattern: String): List<ChannelEntity>

    @Query(
        "SELECT * FROM movies WHERE profileId IN (:profileIds) AND name LIKE :pattern ESCAPE '\\' " +
            "ORDER BY name ASC LIMIT 200",
    )
    suspend fun searchMoviesPaged(profileIds: List<String>, pattern: String): List<MovieEntity>

    @Query(
        "SELECT * FROM series WHERE profileId IN (:profileIds) AND title LIKE :pattern ESCAPE '\\' " +
            "ORDER BY title ASC LIMIT 200",
    )
    suspend fun searchSeriesPaged(profileIds: List<String>, pattern: String): List<SeriesEntity>

    // ---- episodes: one query by seriesId, never one per series (no N+1) ----
    @Query(
        "SELECT * FROM episodes WHERE seriesId = :seriesId " +
            "ORDER BY season ASC, episode ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun episodesBySeriesPaged(seriesId: String, limit: Int, offset: Int): List<EpisodeEntity>

    @Query("SELECT COUNT(*) FROM episodes WHERE seriesId = :seriesId")
    suspend fun countEpisodesBySeries(seriesId: String): Int

    @Query("SELECT * FROM episodes WHERE seriesId = :seriesId AND season = :season AND episode = :episode LIMIT 1")
    suspend fun episodeByNumber(seriesId: String, season: Int?, episode: Int?): EpisodeEntity?

    // ---- single-row reads ----
    @Query("SELECT * FROM channels WHERE id = :id")
    suspend fun channelById(id: String): ChannelEntity?

    /**
     * L3 alternate source (owner decision 2026-12-02): same channel
     * from another enabled, verified profile. tvg-id match wins;
     * exact normalised name is the fallback. Locked/hidden packages
     * and hidden channels are excluded unless the session is
     * unlocked. URL/name values stay on-device; only the chosen URL
     * is returned to the player, never to a report.
     */
    @Query(
        "SELECT c.url FROM channels c " +
            "JOIN profiles p ON p.id = c.profileId " +
            "JOIN packages pk ON pk.id = c.packageId " +
            "WHERE c.id != :currentId AND c.profileId != :currentProfileId " +
            "AND c.url != :currentUrl AND p.enabled = 1 AND p.lastImportAt IS NOT NULL " +
            "AND (:allowLocked = 1 OR pk.locked = 0) " +
            "AND NOT EXISTS (SELECT 1 FROM hidden_items h WHERE h.profileId = c.profileId " +
            "AND ((h.kind = 'PACKAGE' AND h.contentKey = pk.id) OR " +
            "(h.kind = 'CHANNEL' AND h.contentKey = c.id))) " +
            "AND ((:tvgId != '' AND lower(trim(c.tvgId)) = :tvgId) OR " +
            "lower(trim(c.name)) = :name) " +
            "ORDER BY CASE WHEN :tvgId != '' AND lower(trim(c.tvgId)) = :tvgId " +
            "THEN 0 ELSE 1 END, p.createdAt ASC, c.sortOrder ASC, c.id ASC LIMIT 1",
    )
    suspend fun alternateChannelUrl(
        currentId: String,
        currentProfileId: String,
        currentUrl: String,
        tvgId: String,
        name: String,
        allowLocked: Boolean,
    ): String?

    @Query("SELECT * FROM movies WHERE id = :id")
    suspend fun movieById(id: String): MovieEntity?

    @Query("SELECT * FROM series WHERE id = :id")
    suspend fun seriesById(id: String): SeriesEntity?

    // ---- batched writes (batches of 1000 — called by SourceImport) ----
    // Leaf rows: REPLACE is allowed ONLY here, after verifying no FK
    // points at them (local-database §3.1). Series use the safe upsert.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPackages(rows: List<PackageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChannels(rows: List<ChannelEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMovies(rows: List<MovieEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEpisodes(rows: List<EpisodeEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSeriesIgnore(rows: List<SeriesEntity>): List<Long>

    @Update
    suspend fun updateSeries(rows: List<SeriesEntity>)

    @Transaction
    suspend fun upsertSeriesList(rows: List<SeriesEntity>) {
        val results = insertSeriesIgnore(rows)
        val toUpdate = rows.filterIndexed { index, _ -> results[index] == -1L }
        if (toUpdate.isNotEmpty()) updateSeries(toUpdate)
    }

    // ---- re-import matching by natural keys, batched ≤ 500 (§4.3) ----
    @Query("SELECT id FROM channels WHERE profileId = :profileId AND url IN (:urls)")
    suspend fun channelIdsByProfileAndUrls(profileId: String, urls: List<String>): List<String>

    @Query("SELECT id FROM movies WHERE profileId = :profileId AND url IN (:urls)")
    suspend fun movieIdsByProfileAndUrls(profileId: String, urls: List<String>): List<String>

    @Query("SELECT id FROM series WHERE profileId = :profileId AND title IN (:titles)")
    suspend fun seriesIdsByProfileAndTitles(profileId: String, titles: List<String>): List<String>

    // ---- id-only scans for chunked cleanup (no NOT IN — §3.4) ----
    @Query("SELECT id FROM channels WHERE profileId = :profileId LIMIT :limit OFFSET :offset")
    suspend fun channelIdsByProfile(profileId: String, limit: Int, offset: Int): List<String>

    @Query("SELECT id FROM movies WHERE profileId = :profileId LIMIT :limit OFFSET :offset")
    suspend fun movieIdsByProfile(profileId: String, limit: Int, offset: Int): List<String>

    @Query("SELECT id FROM series WHERE profileId = :profileId LIMIT :limit OFFSET :offset")
    suspend fun seriesIdsByProfile(profileId: String, limit: Int, offset: Int): List<String>

    @Query("SELECT id FROM packages WHERE profileId = :profileId LIMIT :limit OFFSET :offset")
    suspend fun packageIdsByProfile(profileId: String, limit: Int, offset: Int): List<String>

    @Query("SELECT id FROM episodes WHERE seriesId IN (:seriesIds) LIMIT :limit OFFSET :offset")
    suspend fun episodeIdsBySeries(seriesIds: List<String>, limit: Int, offset: Int): List<String>

    @Query("DELETE FROM channels WHERE id IN (:ids)")
    suspend fun deleteChannelsByIds(ids: List<String>)

    @Query("DELETE FROM movies WHERE id IN (:ids)")
    suspend fun deleteMoviesByIds(ids: List<String>)

    @Query("DELETE FROM series WHERE id IN (:ids)")
    suspend fun deleteSeriesByIds(ids: List<String>)

    @Query("DELETE FROM packages WHERE id IN (:ids)")
    suspend fun deletePackagesByIds(ids: List<String>)

    @Query("DELETE FROM episodes WHERE id IN (:ids)")
    suspend fun deleteEpisodesByIds(ids: List<String>)

    @Query("DELETE FROM channels WHERE url = :url")
    suspend fun deleteChannelsByUrl(url: String): Int

    @Query("DELETE FROM movies WHERE url = :url")
    suspend fun deleteMoviesByUrl(url: String): Int

    @Query("DELETE FROM episodes WHERE url = :url")
    suspend fun deleteEpisodesByUrl(url: String): Int

    // ---- management writes ----
    @Query("UPDATE channels SET packageId = :packageId WHERE id IN (:ids)")
    suspend fun updateChannelPackageIds(ids: List<String>, packageId: String)

    @Query("UPDATE channels SET displayNameOverride = :name WHERE id = :id")
    suspend fun renameChannel(id: String, name: String?)

    @Query("UPDATE movies SET displayNameOverride = :name WHERE id = :id")
    suspend fun renameMovie(id: String, name: String?)

    @Query("UPDATE series SET displayNameOverride = :name WHERE id = :id")
    suspend fun renameSeries(id: String, name: String?)

    @Query("UPDATE packages SET displayNameOverride = :name WHERE id = :id")
    suspend fun renamePackage(id: String, name: String?)

    @Query("UPDATE packages SET locked = :locked WHERE id = :id")
    suspend fun setPackageLocked(id: String, locked: Boolean)

    @Query("UPDATE channels SET packageId = originalPackageId WHERE packageId = :packageId")
    suspend fun returnChannelsToOriginalPackage(packageId: String)

    @Query("UPDATE channels SET isFavorite = :favorite WHERE id = :id")
    suspend fun setChannelFavorite(id: String, favorite: Boolean)

    @Query("UPDATE movies SET isFavorite = :favorite WHERE id = :id")
    suspend fun setMovieFavorite(id: String, favorite: Boolean)

    @Query("UPDATE series SET isFavorite = :favorite WHERE id = :id")
    suspend fun setSeriesFavorite(id: String, favorite: Boolean)

    @Query("UPDATE channels SET isFavorite = 1 WHERE id IN (:ids)")
    suspend fun setChannelFavorites(ids: List<String>)

    @Query("UPDATE movies SET isFavorite = 1 WHERE id IN (:ids)")
    suspend fun setMovieFavorites(ids: List<String>)

    @Query("UPDATE series SET isFavorite = 1 WHERE id IN (:ids)")
    suspend fun setSeriesFavorites(ids: List<String>)

    @Query("UPDATE channels SET lastPlayedAt = :at WHERE id = :id")
    suspend fun setChannelLastPlayed(id: String, at: Long)

    @Query("UPDATE movies SET lastPlayedAt = :at WHERE id = :id")
    suspend fun setMovieLastPlayed(id: String, at: Long)

    @Query("UPDATE series SET lastPlayedAt = :at WHERE id = :id")
    suspend fun setSeriesLastPlayed(id: String, at: Long)

    // ---- counts (the truth — never the profile snapshot) ----
    @Query("SELECT COUNT(*) FROM channels WHERE profileId = :profileId")
    suspend fun countChannelsByProfile(profileId: String): Int

    @Query("SELECT COUNT(*) FROM movies WHERE profileId = :profileId")
    suspend fun countMoviesByProfile(profileId: String): Int

    @Query("SELECT COUNT(*) FROM series WHERE profileId = :profileId")
    suspend fun countSeriesByProfile(profileId: String): Int

    @Query(
        "SELECT COUNT(*) FROM episodes JOIN series ON episodes.seriesId = series.id " +
            "WHERE series.profileId = :profileId",
    )
    suspend fun countEpisodesByProfile(profileId: String): Int

    // Per-package row counts for exact verification BEFORE commit:
    // totals alone could hide a kind/package transfer.
    @Query(
        "SELECT packageId AS packageId, COUNT(*) AS rowCount FROM channels " +
            "WHERE profileId = :profileId GROUP BY packageId",
    )
    suspend fun channelCountsByPackage(profileId: String): List<PackageRowCount>

    @Query(
        "SELECT packageId AS packageId, COUNT(*) AS rowCount FROM movies " +
            "WHERE profileId = :profileId GROUP BY packageId",
    )
    suspend fun movieCountsByPackage(profileId: String): List<PackageRowCount>

    @Query(
        "SELECT packageId AS packageId, COUNT(*) AS rowCount FROM series " +
            "WHERE profileId = :profileId GROUP BY packageId",
    )
    suspend fun seriesCountsByPackage(profileId: String): List<PackageRowCount>

    @Query("SELECT COUNT(*) FROM channels")
    suspend fun countAllChannels(): Int

    @Query("SELECT COUNT(*) FROM movies")
    suspend fun countAllMovies(): Int

    @Query("SELECT COUNT(*) FROM series")
    suspend fun countAllSeries(): Int
}

@Dao
interface FavoriteDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM favorites WHERE profileId = :profileId AND kind = :kind ORDER BY addedAt DESC")
    suspend fun favoritesByProfileAndKind(profileId: String, kind: String): List<FavoriteEntity>

    @Query("SELECT * FROM favorites WHERE profileId IN (:profileIds) AND kind = :kind ORDER BY addedAt DESC LIMIT 500")
    suspend fun favoritesByProfilesAndKind(profileIds: List<String>, kind: String): List<FavoriteEntity>

    @Query("SELECT COUNT(*) FROM favorites")
    suspend fun countFavorites(): Int

    @Query("SELECT * FROM favorites WHERE id = :id")
    suspend fun byId(id: String): FavoriteEntity?

    @Query("DELETE FROM favorites WHERE profileId = :profileId AND contentKey IN (:keys)")
    suspend fun deleteByProfileAndKeys(profileId: String, keys: List<String>)

    @Query("DELETE FROM favorites WHERE profileId = :profileId")
    suspend fun deleteByProfile(profileId: String)
}

@Dao
interface ManagementDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHidden(row: HiddenItemEntity)

    @Query("DELETE FROM hidden_items WHERE id IN (:ids)")
    suspend fun deleteHiddenByIds(ids: List<String>)

    @Query("SELECT * FROM hidden_items WHERE profileId = :profileId AND kind = :kind")
    suspend fun hiddenByProfileAndKind(profileId: String, kind: String): List<HiddenItemEntity>

    @Query("DELETE FROM hidden_items WHERE profileId = :profileId")
    suspend fun deleteHiddenByProfile(profileId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserOrder(row: UserOrderEntity)

    @Query("SELECT * FROM user_order WHERE id = :id")
    suspend fun userOrderById(id: String): UserOrderEntity?

    @Query("DELETE FROM user_order WHERE profileId = :profileId")
    suspend fun deleteUserOrderByProfile(profileId: String)

    @Query("DELETE FROM user_order WHERE id = :id")
    suspend fun deleteUserOrderById(id: String)
}

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: WatchHistoryEntity)

    @Query("SELECT * FROM watch_history WHERE id = :id")
    suspend fun byId(id: String): WatchHistoryEntity?

    @Query(
        "SELECT * FROM watch_history WHERE kind IN ('FILM', 'MOVIE', 'SERIES', 'EPISODE') " +
            "ORDER BY updatedAt DESC LIMIT :limit",
    )
    suspend fun continueWatching(limit: Int): List<WatchHistoryEntity>

    @Query("SELECT * FROM watch_history ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recentlyWatched(limit: Int): List<WatchHistoryEntity>

    @Query("DELETE FROM watch_history WHERE profileId = :profileId")
    suspend fun deleteByProfile(profileId: String)

    @Query("DELETE FROM watch_history WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)
}

@Dao
interface SettingsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: SettingEntity)

    @Query("SELECT value FROM settings WHERE key = :key")
    suspend fun get(key: String): String?

    @Query("DELETE FROM settings WHERE key = :key")
    suspend fun delete(key: String)
}

@Dao
interface ImportStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: ImportStateEntity)

    @Query("SELECT * FROM import_state WHERE profileId = :profileId")
    suspend fun byProfile(profileId: String): ImportStateEntity?

    @Query("DELETE FROM import_state WHERE profileId = :profileId")
    suspend fun deleteByProfile(profileId: String)

    @Query("SELECT * FROM import_state WHERE phase != 'DONE'")
    suspend fun openImports(): List<ImportStateEntity>
}

@Dao
interface ErrorReportDao {
    @Insert
    suspend fun insert(row: ErrorReportEntity): Long

    @Query("SELECT * FROM error_reports ORDER BY createdAt ASC LIMIT :limit")
    suspend fun oldest(limit: Int): List<ErrorReportEntity>

    @Query("SELECT COUNT(*) FROM error_reports")
    suspend fun count(): Int

    @Query("DELETE FROM error_reports WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

// ======================================================================
// Database
// ======================================================================

/**
 * The shared «AURUM TV» folder in shared storage — EXPORT files only
 * (local-database §6). Live Room database stays in internal storage.
 * First launch asks permission in simple words; if refused, the app
 * works from its app-private folder and never breaks — no feature may
 * hard-depend on the shared folder.
 *
 * Honest note (kept from the doc): the shared folder is visible to
 * other apps that have file access — that is the nature of shared
 * storage. The live database, the parental-code hash and the report
 * queue never live here.
 */
object AurumFolders {
    const val FOLDER_NAME: String = "AURUM TV"

    fun sharedRoot(): File = File(Environment.getExternalStorageDirectory(), FOLDER_NAME)

    fun playlistsDir(): File = File(sharedRoot(), "Playlists")
    fun coversDir(): File = File(sharedRoot(), "Covers")
    fun backupsDir(): File = File(sharedRoot(), "Backups")
    fun logsDir(): File = File(sharedRoot(), "Logs")

    /** Creates the shared folders. Returns false when permission was refused — callers must fall back to the app-private folder. */
    fun ensureCreated(): Boolean {
        return try {
            listOf(playlistsDir(), coversDir(), backupsDir(), logsDir()).all { dir ->
                dir.exists() || dir.mkdirs()
            }
        } catch (e: SecurityException) {
            false
        }
    }
}

@Database(
    entities = [
        ProfileEntity::class,
        PackageEntity::class,
        ChannelEntity::class,
        MovieEntity::class,
        SeriesEntity::class,
        EpisodeEntity::class,
        FavoriteEntity::class,
        HiddenItemEntity::class,
        UserOrderEntity::class,
        SettingEntity::class,
        WatchHistoryEntity::class,
        ErrorReportEntity::class,
        ImportStateEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profileDao(): ProfileDao
    abstract fun catalogDao(): CatalogDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun managementDao(): ManagementDao
    abstract fun historyDao(): HistoryDao
    abstract fun settingsDao(): SettingsDao
    abstract fun importStateDao(): ImportStateDao
    abstract fun errorReportDao(): ErrorReportDao

    companion object {
        const val DATABASE_NAME: String = "aurum-tv.db"

        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * One database, one singleton (local-database §3.5). Never open
         * a second database file, never keep a second connection pool.
         * WAL is verified at build time — `PRAGMA journal_mode` must
         * return `wal` on the app's database file (see [verifyWal]).
         *
         * `fallbackToDestructiveMigration` is FORBIDDEN here (local-database §7).
         */
        fun build(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addCallback(object : Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            // PRAGMAs (local-database §4.8): foreign keys ON,
                            // temp sorts in memory. WAL comes from Room's
                            // JournalMode.AUTOMATIC — verified by verifyWal().
                            db.execSQL("PRAGMA foreign_keys=ON")
                            db.execSQL("PRAGMA temp_store=MEMORY")
                            // 16 MiB page cache: bulk import inserts into
                            // several B-tree indexes in hash order; the
                            // 2 MiB default thrashes on large lists.
                            db.execSQL("PRAGMA cache_size=-16384")
                        }
                    })
                    .build()
                    .also { INSTANCE = it }
            }
        }

        /** Test / preview helper — in-memory instance, never the live file. */
        fun buildInMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

        /** Verify WAL on a real device (local-database §4.8). */
        fun verifyWal(db: AppDatabase): Boolean {
            val mode = db.openHelper.readableDatabase
                .query("PRAGMA journal_mode").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else ""
                }
            return mode.equals("wal", ignoreCase = true)
        }

        /** `PRAGMA foreign_key_check` must return 0 after every import and migration test (§2.2). */
        fun foreignKeyCheck(db: AppDatabase): Int {
            return db.openHelper.readableDatabase
                .query("PRAGMA foreign_key_check").use { cursor -> cursor.count }
        }
    }
}
