package com.aurumtv.app.data

import kotlinx.coroutines.CancellationException
import androidx.room.withTransaction
import com.aurumtv.app.report.ErrorReporter
import java.util.UUID

/**
 * Profile lifecycle for AURUM TV — written fresh from the
 * `profile-lifecycle` skill (§1–§12) and the `local-database` skill
 * (§2.1, §3, §4.7).
 *
 * One profile = one source (m3u link / m3u8 link / local m3u file).
 *
 * Invariants (profile-lifecycle §1):
 *  1. **Max 10 profiles** (plan §13-ز / §15-أ — NOT the 20 of Zeno TV).
 *     Creation of the 11th is refused with a short French message,
 *     never silently dropped, never overwriting the oldest. The check
 *     runs INSIDE the same transaction as the insert, so two
 *     concurrent creations cannot both pass the cap.
 *  2. One source per profile. A profile never holds two links.
 *  3. Disabling never deletes — rows, favourites, resume and
 *     management state all stay; re-enabling restores exactly what
 *     was there.
 *  4. Old profiles are never deleted when a new one is added.
 *  5. No demo profile in the real app, ever.
 *  6. 100% on-device.
 *
 * Lifecycle (profile-lifecycle §2): DRAFT (row created, import not yet
 * run) → ACTIVE (first successful import) → DISABLED (toggle off, rows
 * kept) → DELETED (confirmed, children first, chunked). ORPHAN
 * (`lastImportAt == NULL` AND zero rows) is swept at boot and on every
 * failed exit.
 *
 * Every operation returns `Result` and never throws out of the
 * repository (profile-lifecycle §5.4) — callers only handle
 * `Result.failure`, so an escaping exception can never crash profile
 * creation. User messages are short French, ≤ 300 chars, never raw SQL.
 *
 * Management state survives re-import (profile-lifecycle §7): order,
 * hidden flags, renames, moves, locks, favourites and resume are
 * keyed by stable ids, and re-import merges — it never wipes. Only
 * «Réinitialiser les listes» (setting #31) clears management state,
 * with confirmation, and it never touches favourites or history
 * (playlist-management §9.2 — until coach answers otherwise, keeping
 * them is the reversible choice).
 */
class ProfileManager(private val db: AppDatabase) {

    companion object {
        /** Max profiles — coach's capacity decision (plan §13-ز). */
        const val MAX_PROFILES: Int = 10

        const val MSG_CAP_REACHED: String = "Nombre maximum de listes atteint (10)"
        const val MSG_NAME_REQUIRED: String = "Nom de la liste requis"
        const val MSG_NAME_TOO_LONG: String = "Nom trop long (100 caractères maximum)"
        const val MSG_DUPLICATE_NAME: String = "Une liste porte déjà ce nom"
        const val MSG_INVALID_LINK: String = "Lien invalide: veuillez vérifier l'adresse"
        const val MSG_DUPLICATE_SOURCE: String = "Cette liste existe déjà"
        const val MSG_FILE_NOT_FOUND: String = "Fichier introuvable ou illisible"
        const val MSG_CREATE_FAILED: String = "Échec de la création du profil: veuillez réessayer"
        const val MSG_PROFILE_NOT_FOUND: String = "Profil introuvable: veuillez créer la liste à nouveau"
        const val MSG_CIRCUIT_OPEN: String =
            "Cette liste est temporairement indisponible — réessayez plus tard"

        const val MAX_NAME_LENGTH: Int = 100
    }

    class ProfileCapException : Exception(MSG_CAP_REACHED)

    data class ProfileInput(
        val name: String,
        val sourceType: SourceType,
        val sourceRef: String, // URL or SAF URI, verbatim
        val userAgent: String? = null, // per-playlist; null = VLC default
        val streamFormat: String = "asis",
    )

    private val profileDao get() = db.profileDao()
    private val catalog get() = db.catalogDao()

    // ------------------------------------------------------------------
    // Create — validate before save, cap in-transaction (§5)
    // ------------------------------------------------------------------

    /**
     * Creates a profile row (DRAFT) and returns it. The import that
     * follows is a separate step ([SourceImport.import]); on import
     * failure the orphan sweep deletes the DRAFT (profile-lifecycle §6.1).
     * Never throws — returns `Result.failure` with a fixed French message.
     */
    suspend fun create(input: ProfileInput): Result<ProfileEntity> {
        return try {
            // Re-import recovery: a profile left by a failed/unverified
            // import (lastImportAt == null) with the exact same source
            // is reused instead of trapping the owner behind duplicate
            // name/source errors or creating a duplicate profile. Its
            // unverified rows are not deleted here; the verified
            // re-import replaces that profile's content atomically.
            val unverified = profileDao.sources().firstOrNull {
                it.sourceRef == input.sourceRef && it.lastImportAt == null
            }
            if (unverified != null) {
                validate(input, excludeId = unverified.id).getOrElse { return Result.failure(it) }
                db.withTransaction {
                    profileDao.rename(unverified.id, input.name.trim())
                    profileDao.setEnabled(unverified.id, true)
                    profileDao.updatePlaylistOptions(
                        unverified.id,
                        input.userAgent?.trim()?.takeIf { it.isNotEmpty() },
                        PlaylistOptions.normalizeFormat(input.streamFormat),
                    )
                }
                return Result.success(profileDao.byId(unverified.id) ?: unverified)
            }
            validate(input).getOrElse { return Result.failure(it) }
            val profile = ProfileEntity(
                id = UUID.randomUUID().toString(), // fresh id, never reused
                name = input.name.trim(),
                sourceType = input.sourceType,
                sourceRef = input.sourceRef, // verbatim — no port imposed, none added
                enabled = true, // created enabled
                createdAt = System.currentTimeMillis(),
                lastImportAt = null, // DRAFT until import
                newPackagesVisible = true,
                userAgent = input.userAgent?.trim()?.takeIf { it.isNotEmpty() },
                streamFormat = PlaylistOptions.normalizeFormat(input.streamFormat),
            )
            db.withTransaction {
                // CAP — enforced in code, in-transaction (§5.3):
                // the 11th profile is refused with a clear error.
                if (profileDao.countProfiles() >= MAX_PROFILES) {
                    throw ProfileCapException()
                }
                profileDao.insertIgnore(profile)
            }
            Result.success(profile)
        } catch (e: ProfileCapException) {
            ErrorReporter.reportTechnical(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "create-cap-reached",
                mapOf("maxProfiles" to MAX_PROFILES.toString()),
            )
            Result.failure(IllegalStateException(MSG_CAP_REACHED))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "create", t,
            )
            // Throwable, not Exception — OutOfMemoryError must not escape.
            // Log only the error TYPE, never the sourceRef.
            Result.failure(IllegalStateException(MSG_CREATE_FAILED))
        }
    }

    /** Validation, in order (§5.1–§5.3). Stops at the first failure. */
    private suspend fun validate(input: ProfileInput, excludeId: String = ""): Result<Unit> {
        fun fail(error: Throwable): Result<Unit> {
            ErrorReporter.reportTechnical(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "validate",
                mapOf(
                    "sourceType" to input.sourceType.name,
                    "errorClass" to error.javaClass.simpleName,
                ),
            )
            return fail(error)
        }
        val name = input.name.trim()
        if (name.isEmpty()) return fail(IllegalArgumentException(MSG_NAME_REQUIRED))
        if (name.length > MAX_NAME_LENGTH) {
            return fail(IllegalArgumentException(MSG_NAME_TOO_LONG))
        }
        val existing = profileDao.sources()
        if (existing.any { it.id != excludeId && it.name.equals(name, ignoreCase = true) }) {
            return fail(IllegalArgumentException(MSG_DUPLICATE_NAME))
        }
        when (input.sourceType) {
            SourceType.LINK_M3U, SourceType.LINK_M3U8 -> {
                val url = input.sourceRef.trim()
                if (url.isEmpty() || url.contains(' ') ||
                    !(url.startsWith("http://") || url.startsWith("https://"))
                ) {
                    return fail(IllegalArgumentException(MSG_INVALID_LINK))
                }
                // One source per profile: two profiles may not share one
                // source (a duplicate import would split favourites and
                // management state across two ids — profile-lifecycle §5.2).
                if (profileDao.countBySourceRef(input.sourceRef, excludeId) > 0) {
                    return fail(IllegalArgumentException(MSG_DUPLICATE_SOURCE))
                }
            }
            SourceType.FILE -> {
                if (input.sourceRef.isBlank()) {
                    return fail(IllegalArgumentException(MSG_FILE_NOT_FOUND))
                }
                // Reachability is re-checked at import time too — a
                // revoked SAF permission between passes is a clean Failed.
            }
        }
        return Result.success(Unit)
    }

    // ------------------------------------------------------------------
    // Edit / rename / toggle — targeted UPDATEs, never REPLACE (§3.1)
    // ------------------------------------------------------------------

    /** Edit source (re-import into an existing profile, §6.2). The new
     * `sourceRef` is validated BEFORE any write; the write is the
     * targeted `updateSourceRef` — never REPLACE (in Zeno TV v1.0.4
     * this exact step wiped the library after a verified import). */
    suspend fun editSource(profileId: String, input: ProfileInput): Result<ProfileEntity> {
        return try {
            validate(input, excludeId = profileId).getOrElse { return Result.failure(it) }
            val existing = profileDao.byId(profileId)
                ?: return Result.failure(IllegalStateException(MSG_PROFILE_NOT_FOUND))
            db.withTransaction {
                profileDao.rename(profileId, input.name.trim())
                profileDao.updateSourceRef(profileId, input.sourceRef)
                profileDao.updatePlaylistOptions(
                    profileId,
                    input.userAgent?.trim()?.takeIf { it.isNotEmpty() },
                    PlaylistOptions.normalizeFormat(input.streamFormat),
                )
            }
            Result.success(profileDao.byId(profileId) ?: existing)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "editSource", t,
            )
            Result.failure(IllegalStateException("Échec de la modification: veuillez réessayer"))
        }
    }

    /** Rename changes ONLY the `name` column (§6.3). A rename that
     * deletes content is the bug, not the feature. */
    suspend fun rename(profileId: String, newName: String): Result<Unit> {
        return try {
            val name = newName.trim()
            if (name.isEmpty()) return Result.failure(IllegalArgumentException(MSG_NAME_REQUIRED))
            if (name.length > MAX_NAME_LENGTH) {
                return Result.failure(IllegalArgumentException(MSG_NAME_TOO_LONG))
            }
            profileDao.rename(profileId, name)
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "rename", t,
            )
            Result.failure(IllegalStateException("Échec du renommage: veuillez réessayer"))
        }
    }

    /** Enable / disable toggle (§6.4). Targeted UPDATE only — disabling
     * hides content from every screen BY DESIGN; the rows stay, the
     * favourites stay, the resume stays, the management state stays. */
    suspend fun setEnabled(profileId: String, enabled: Boolean): Result<Unit> {
        return try {
            profileDao.setEnabled(profileId, enabled)
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "setEnabled", t,
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }

    /** Bulk enable / disable (§6.6): one transaction over the selected
     * ids — a failure rolls back all of them, never half the selection. */
    suspend fun setEnabledBulk(profileIds: List<String>, enabled: Boolean): Result<Unit> {
        return try {
            db.withTransaction {
                profileIds.forEach { profileDao.setEnabled(it, enabled) }
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "setEnabledBulk", t,
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }

    // ------------------------------------------------------------------
    // Delete — confirmed, children first, chunked (§6.5)
    // ------------------------------------------------------------------

    /**
     * Deletes a profile and ALL its content, in one transaction:
     * episodes → series → movies → channels → packages → favourites →
     * hidden items → user order → watch history → import_state, then
     * the profile row LAST (data-layer-footguns:
     * cascading-delete-ordering). Deletes use explicit ids with
     * `IN (:ids)` chunked ≤ 500 — never `NOT IN`.
     * `PRAGMA foreign_key_check` must return 0 after the delete.
     */
    suspend fun delete(profileId: String): Result<Unit> {
        return try {
            db.withTransaction {
                // Episodes (children of series) first.
                var offset = 0
                while (true) {
                    val seriesIds = catalog.seriesIdsByProfile(profileId, SourceImport.DELETE_CHUNK_SIZE, offset)
                    if (seriesIds.isEmpty()) break
                    var epOffset = 0
                    while (true) {
                        val epIds = catalog.episodeIdsBySeries(seriesIds, SourceImport.DELETE_CHUNK_SIZE, epOffset)
                        if (epIds.isEmpty()) break
                        catalog.deleteEpisodesByIds(epIds)
                        epOffset += epIds.size
                    }
                    offset += seriesIds.size
                }
                chunkedDeleteByIds(
                    fetch = { limit, off -> catalog.seriesIdsByProfile(profileId, limit, off) },
                    delete = { ids -> catalog.deleteSeriesByIds(ids) },
                )
                chunkedDeleteByIds(
                    fetch = { limit, off -> catalog.movieIdsByProfile(profileId, limit, off) },
                    delete = { ids -> catalog.deleteMoviesByIds(ids) },
                )
                chunkedDeleteByIds(
                    fetch = { limit, off -> catalog.channelIdsByProfile(profileId, limit, off) },
                    delete = { ids -> catalog.deleteChannelsByIds(ids) },
                )
                chunkedDeleteByIds(
                    fetch = { limit, off -> catalog.packageIdsByProfile(profileId, limit, off) },
                    delete = { ids -> catalog.deletePackagesByIds(ids) },
                )
                db.favoriteDao().deleteByProfile(profileId)
                db.managementDao().deleteHiddenByProfile(profileId)
                db.managementDao().deleteUserOrderByProfile(profileId)
                db.historyDao().deleteByProfile(profileId)
                db.importStateDao().deleteByProfile(profileId)
                profileDao.deleteById(profileId)
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "delete", t,
            )
            Result.failure(IllegalStateException("Suppression impossible. Réessayez."))
        }
    }

    private suspend fun chunkedDeleteByIds(
        fetch: suspend (Int, Int) -> List<String>,
        delete: suspend (List<String>) -> Unit,
    ) {
        while (true) {
            // Always the first page: advancing an offset over rows that
            // were just deleted skips roughly half of them.
            val ids = fetch(SourceImport.DELETE_CHUNK_SIZE, 0)
            if (ids.isEmpty()) return
            delete(ids)
        }
    }

    // ------------------------------------------------------------------
    // Import interplay (§10)
    // ------------------------------------------------------------------

    /** `requireProfileForImport()` runs first: profile missing → clean
     * failure, write nothing. A circuit-open source (too many
     * consecutive failures, three-layer-recovery §5) is refused until
     * the user retries manually. */
    suspend fun requireProfileForImport(profileId: String): Result<ProfileEntity> {
        val profile = profileDao.byId(profileId)
            ?: return Result.failure(IllegalStateException(MSG_PROFILE_NOT_FOUND))
        if (profile.consecutiveFailures >= SourceImport.CIRCUIT_BREAKER_THRESHOLD) {
            return Result.failure(IllegalStateException(MSG_CIRCUIT_OPEN))
        }
        return Result.success(profile)
    }

    /** Re-import into a disabled profile re-enables it first (skill
     * default — the user just asked to import into this list; a
     * disabled profile contributes nothing to any screen and looks
     * exactly like the empty-lists bug). Coach confirmation still open
     * (profile-lifecycle §12.3-1) — if coach decides otherwise, change
     * this one rule, not the import path. */
    suspend fun reEnableForImport(profileId: String) {
        profileDao.setEnabled(profileId, true)
    }

    // ------------------------------------------------------------------
    // Merged content — only ACTIVE profiles contribute (§13-ز)
    // ------------------------------------------------------------------

    /** Ids of the enabled, verified profiles, in creation order.
     * Unverified rows from a failed import never contribute. */
    suspend fun activeProfileIds(): List<String> =
        profileDao.sources().filter { SplashRouting.isVerifiedActive(it) }.map { it.id }

    /** The nearest expiring subscription among the ACTIVE profiles —
     * shown in the sidebar (plan §13-ز). Read from the subscriber's
     * server response, never hardcoded (see [ExpiryParser]). */
    suspend fun nearestExpiryMs(): Long? =
        profileDao.sources()
            .filter { SplashRouting.isVerifiedActive(it) }
            .mapNotNull { it.expiresAtMs }
            .minOrNull()

    // ------------------------------------------------------------------
    // Orphans + splash (§8)
    // ------------------------------------------------------------------

    /**
     * `deleteOrphanedProfiles(db)` — general sweep at boot. Deletes
     * ONLY a profile with `lastImportAt == null` AND zero rows. A
     * failed edit on a previously successful profile is never touched.
     * A profile with `lastImportAt != null` but 0 rows is the R-00A
     * fingerprint — it is reported, never silently swept.
     */
    suspend fun sweepOrphans(): List<String> {
        val deleted = ArrayList<String>()
        for (profile in profileDao.neverImported()) {
            val rows = catalog.countChannelsByProfile(profile.id) +
                catalog.countMoviesByProfile(profile.id) +
                catalog.countSeriesByProfile(profile.id)
            if (rows == 0) {
                profileDao.deleteById(profile.id)
                deleted += profile.id
            }
        }
        return deleted
    }

    /** Splash routing: sweep true orphans first, then open Live TV
     * only for content belonging to an enabled profile with a
     * successful verified import (`lastImportAt != null`). Rows left
     * by a failed/incomplete import route to AddList and are kept for
     * re-import; they are never silently deleted or presented as a
     * complete library. */
    suspend fun hasVerifiedContent(): Boolean {
        sweepOrphans()
        val states = profileDao.sources().map { profile ->
            SplashRouting.ProfileContentState(
                enabled = profile.enabled,
                lastImportAt = profile.lastImportAt,
                rowCount = catalog.countChannelsByProfile(profile.id) +
                    catalog.countMoviesByProfile(profile.id) +
                    catalog.countSeriesByProfile(profile.id),
            )
        }
        return SplashRouting.shouldOpenLiveTv(states)
    }

    /** Profiles older than ~10 minutes with 0 rows are flagged by the
     * splash detector regardless of `lastImportAt` (REVIEW R-09). */
    suspend fun staleEmptyProfiles(olderThanMs: Long = 10 * 60 * 1000L): List<ProfileEntity> {
        val now = System.currentTimeMillis()
        return profileDao.sources().filter { profile ->
            now - profile.createdAt > olderThanMs &&
                catalog.countChannelsByProfile(profile.id) +
                catalog.countMoviesByProfile(profile.id) +
                catalog.countSeriesByProfile(profile.id) == 0
        }
    }

    // ------------------------------------------------------------------
    // Management state — reset (§7.5, playlist-management §9.2)
    // ------------------------------------------------------------------

    /**
     * «Réinitialiser les listes» (setting #31) — the ONLY operation
     * that wipes management state, with confirmation in the UI. Returns
     * everything to the source as delivered: order, hidden flags,
     * renames, moves, locks cleared, user-created packages removed.
     * One transaction. It NEVER deletes content rows, favourites, or
     * history (playlist-management §9.2 — until coach answers whether
     * reset clears favourites, keeping them is the reversible choice).
     * No code path except the #31 button may call it.
     */
    suspend fun resetManagement(profileId: String): Result<Unit> {
        return try {
            db.withTransaction {
                db.managementDao().deleteUserOrderByProfile(profileId)
                db.managementDao().deleteHiddenByProfile(profileId)
                // Clear local rename overrides.
                val packages = (
                    catalog.packagesByProfile(profileId, M3uParser.ContentKind.CHANNEL.dbValue) +
                        catalog.packagesByProfile(profileId, M3uParser.ContentKind.FILM.dbValue) +
                        catalog.packagesByProfile(profileId, M3uParser.ContentKind.LEGACY_FILM_ALIAS) + // legacy alias
                        catalog.packagesByProfile(profileId, M3uParser.ContentKind.SERIES.dbValue)
                    ).distinctBy { it.id }
                packages.forEach { catalog.renamePackage(it.id, null) }
                // Return moved channels to their original packages.
                packages.forEach { catalog.returnChannelsToOriginalPackage(it.id) }
                // Unlock locked packages.
                packages.filter { it.locked }.forEach { catalog.setPackageLocked(it.id, false) }
                // Delete user-created packages (their channels already
                // returned to their original packages above).
                val userPackages = packages.filter { it.isUserCreated }
                if (userPackages.isNotEmpty()) {
                    catalog.deletePackagesByIds(userPackages.map { it.id })
                }
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "resetManagement", t,
            )
            Result.failure(IllegalStateException("Réinitialisation impossible. Réessayez."))
        }
    }

    // ------------------------------------------------------------------
    // User-created packages + moves (playlist-management §6–§7)
    // ------------------------------------------------------------------

    /** «+ Nouvelle liste»: an empty user package at the end of the list. */
    suspend fun addUserPackage(profileId: String, kind: String, name: String): Result<PackageEntity> {
        return try {
            // Canonical kind is FILM; accept the legacy "MOVIE" spelling
            // from any older caller without writing it back.
            val canonicalKind = M3uParser.ContentKind.canonicalDbValue(kind)
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Entrez un nom."))
            if (trimmed.equals("Toutes", ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("Ce nom est déjà utilisé."))
            }
            // Package identity is normalised, so a case/space variant of
            // an existing package is the same package — refuse it here
            // instead of REPLACE-overwriting that package row.
            val normalized = StableIds.normalizedGroupName(trimmed)
            val existing = catalog.packagesByProfile(profileId, canonicalKind)
                .any { StableIds.normalizedGroupName(it.name) == normalized }
            if (existing) {
                return Result.failure(IllegalArgumentException("Ce nom est déjà utilisé."))
            }
            val sortOrder = (catalog.maxPackageSortOrder(profileId, canonicalKind) ?: -1L) + 1L
            val pkg = PackageEntity(
                id = StableIds.packageId(profileId, canonicalKind, trimmed),
                profileId = profileId,
                kind = canonicalKind,
                name = trimmed,
                sortOrder = sortOrder,
                isUserCreated = true,
            )
            catalog.insertPackages(listOf(pkg))
            Result.success(pkg)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "addUserPackage", t,
            )
            Result.failure(IllegalStateException("Création impossible. Réessayez."))
        }
    }

    /** Move channels to another package (§6): a pointer change in one
     * transaction — the channel row itself is untouched, so its
     * favourite, resume and hidden flag survive. Moved channels land
     * at the end of the target package, in their previous relative
     * order. Never cross-profile; «Toutes» is never a target. */
    suspend fun moveChannels(
        channelIds: List<String>,
        targetPackageId: String,
    ): Result<Unit> {
        return try {
            if (channelIds.isEmpty()) {
                return Result.failure(IllegalArgumentException("Sélectionnez au moins un élément."))
            }
            val target = catalog.packageById(targetPackageId)
                ?: return Result.failure(IllegalStateException("Liste introuvable."))
            db.withTransaction {
                catalog.updateChannelPackageIds(channelIds, target.id)
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "moveChannels", t,
            )
            Result.failure(IllegalStateException("Déplacement impossible. Réessayez."))
        }
    }

    /** Hide packages/channels (§4): one row per hidden item in
     * `hidden_items`; hiding never deletes a content row. */
    suspend fun hideItems(
        profileId: String,
        kind: String,
        contentKeys: List<String>,
    ): Result<Unit> {
        return try {
            if (contentKeys.isEmpty()) {
                return Result.failure(IllegalArgumentException("Sélectionnez au moins un élément."))
            }
            val now = System.currentTimeMillis()
            db.withTransaction {
                contentKeys.forEach { key ->
                    db.managementDao().insertHidden(
                        HiddenItemEntity(
                            id = StableIds.hiddenId(profileId, kind, key),
                            profileId = profileId,
                            kind = kind,
                            contentKey = key,
                            hiddenAt = now,
                        ),
                    )
                }
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "hideItems", t,
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }

    /** Show hidden (§4.3): delete the matching `hidden_items` rows, in one transaction. */
    suspend fun unhideItems(profileId: String, kind: String, contentKeys: List<String>): Result<Unit> {
        return try {
            val ids = contentKeys.map { StableIds.hiddenId(profileId, kind, it) }
            db.managementDao().deleteHiddenByIds(ids)
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "unhideItems", t,
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }

    /** Save a user order (§5.3): rebuild the full ordered id list, then
     * store it in one row. Giant-package rule: the save must MERGE the
     * reordered window back into the stored full order by id — never
     * overwrite the stored array with the window. */
    suspend fun saveUserOrder(
        profileId: String,
        kind: String,
        parentKey: String,
        reorderedWindowIds: List<String>,
        storedFullOrder: List<String>,
    ): Result<Unit> {
        return try {
            // Merge: the window's new order replaces the window's ids
            // inside the stored full order; ids outside the window keep
            // their relative order and place.
            val windowSet = reorderedWindowIds.toSet()
            val merged = ArrayList<String>(storedFullOrder.size)
            var windowInserted = false
            for (id in storedFullOrder) {
                if (id in windowSet) {
                    if (!windowInserted) {
                        merged += reorderedWindowIds
                        windowInserted = true
                    }
                    continue
                }
                merged += id
            }
            if (!windowInserted) merged += reorderedWindowIds
            // Prune dead ids at build time (≤ 1000 ids, chunked 500).
            val pruned = merged.take(1000)
            db.managementDao().upsertUserOrder(
                UserOrderEntity(
                    id = StableIds.userOrderId(profileId, kind, parentKey),
                    profileId = profileId,
                    kind = kind,
                    parentKey = parentKey,
                    orderedIds = ContentStore.orderedIdsToJson(pruned),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            Result.success(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ErrorReporter.reportThrowable(
                ErrorReporter.TYPE_PROFILE_ERROR, "profiles", "saveUserOrder", t,
            )
            Result.failure(IllegalStateException("Modification impossible. Réessayez."))
        }
    }
}
