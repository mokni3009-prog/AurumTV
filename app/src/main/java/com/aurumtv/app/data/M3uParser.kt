package com.aurumtv.app.data

import java.io.BufferedReader
import java.io.StringReader
import java.security.MessageDigest

/**
 * M3U / M3U8 playlist parser — AURUM TV, written fresh from the
 * `m3u-parser` skill (no code copied from any other app).
 *
 * Contract (skill §1):
 *  1. Complete load, no silent loss — every playable line becomes an
 *     entry; `#EXTINF` headers with no URL are COUNTED as malformed
 *     and reported, never hidden.
 *  2. One line state machine, four entry points, identical behaviour
 *     (`parse` / `discover` / `forEachEntry` / `streamEntries` all
 *     run the same machine — `streamEntries` IS the implementation).
 *  3. Streaming, always — line by line from a [BufferedReader];
 *     `parse(text)` exists only for the self-test / small inputs.
 *  4. Classification is decided here, once (CHANNEL / FILM / SERIES).
 *  5. No EPG, ever — `x-tvg-url` is ignored, never read, never fetched.
 *
 * Pure Kotlin — no Android imports — so it is testable on the plain JVM
 * (awesome-android-architecture: the parser is domain logic, it must
 * not depend on the framework).
 *
 * Memory (skill §10, proven shape): discovery keeps nothing but
 * MD5-128 keys for series and (kind, group) keys for packages;
 * streaming is one line in, one entry out — flat ~75 MB at 900,203
 * entries in one list. No regex is ever run over a whole `#EXTINF`
 * line (skill §9 — the freeze lesson); the attribute scan is a linear
 * hand scan of the header only.
 *
 * Privacy: the parser never logs a title, a URL or a line — counts
 * only (skill §12).
 */
object M3uParser {

    // ------------------------------------------------------------------
    // Public shapes
    // ------------------------------------------------------------------

    enum class ContentKind { CHANNEL, FILM, SERIES }

    data class M3uEntry(
        val title: String,
        val url: String,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val kind: ContentKind,
        /** Series base title, e.g. "Breaking Bad" for "Breaking Bad S01E01". */
        val seriesTitle: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
    )

    data class ParseResult(
        val entries: List<M3uEntry>,
        /** `#EXTINF` headers with no URL after them. */
        val malformedLines: Int,
        /** Single HLS media playlist, not a channel list. */
        val mediaPlaylist: Boolean = false,
    )

    data class Discovery(
        val channels: Int,
        val films: Int,
        /** DISTINCT series, never episode lines. */
        val series: Int,
        /** Distinct (kind, group) packages. */
        val packages: Int,
        /** channels + films + individual episodes. */
        val totalEntries: Int,
        val malformed: Int,
        val mediaPlaylist: Boolean = false,
    )

    data class Classification(
        val channels: List<M3uEntry>,
        val films: List<M3uEntry>,
        val series: List<M3uEntry>,
    )

    /**
     * Pull-style lazy stream. The caller owns the reader and MUST close
     * it (e.g. with `use`) after the loop. [malformed] and
     * [mediaPlaylist] are valid only once the sequence is exhausted.
     */
    class EntryStream internal constructor(
        val sequence: Sequence<M3uEntry>,
        internal val malformedRef: IntRef,
        internal val mediaPlaylistRef: BooleanRef,
    ) {
        val malformed: Int get() = malformedRef.value
        val mediaPlaylist: Boolean get() = mediaPlaylistRef.value
    }

    internal class IntRef(var value: Int = 0)
    internal class BooleanRef(var value: Boolean = false)

    // ------------------------------------------------------------------
    // Classification word sets (skill §5) — order is the rule:
    // SERIES first, then FILM, then CHANNEL.
    // ------------------------------------------------------------------

    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS =
        listOf("film", "movie", "cinéma", "cinema", "vod", "فيلم", "أفلام", "افلام")

    /** VOD file extensions — `.ts` is deliberately NOT here (§5.3). */
    private val VOD_EXTS = listOf(".mkv", ".mp4", ".avi", ".mov", ".webm", ".m4v")

    /** Bare-URL media extensions — `.ts` IS here (§5.3: the two sets differ on purpose). */
    private val VIDEO_EXTS = VOD_EXTS + ".ts"

    /** Extraction regex: WITH word boundaries (skill §5.4 — the asymmetry is intentional). */
    private val SERIES_EPISODE_FULL = Regex("(?i)\\bs(\\d{1,2})e(\\d{1,3})\\b")

    private val URL_LIKE = Regex("^(https?|rtsp|rtmp|rtmps|mms|ftp|file)://.+", RegexOption.IGNORE_CASE)

    // ------------------------------------------------------------------
    // Entry points — all adapters over streamEntries (§2)
    // ------------------------------------------------------------------

    /**
     * Pass 1 of the import: counts only, keeps no entry.
     * The returned [Discovery.totalEntries] is the load phase's progress total.
     * Closes the reader.
     */
    fun discover(
        reader: BufferedReader,
        onProgress: (Int) -> Unit = {},
        onDiscovery: (Discovery) -> Unit = {},
    ): Discovery {
        val stream = streamEntries(reader, onProgress)
        var channels = 0
        var films = 0
        var episodeLines = 0
        val seriesKeys = HashSet<LongPair>()
        val packageKeys = HashSet<String>()
        // Provider lists are normally grouped consecutively; caching the
        // last package/series avoids rebuilding keys and re-hashing the
        // same series for every episode line.
        var lastPackageKind: ContentKind? = null
        var lastPackageGroup: String? = null
        var lastSeriesBase: String? = null
        var lastSeriesGroup: String? = null
        var lastSeriesKey: LongPair? = null
        fun snapshot(): Discovery = Discovery(
            channels = channels,
            films = films,
            series = seriesKeys.size,
            packages = packageKeys.size,
            totalEntries = channels + films + episodeLines,
            malformed = stream.malformed,
            mediaPlaylist = stream.mediaPlaylist,
        )
        reader.use {
            for (entry in stream.sequence) {
                val group = entry.group?.ifBlank { null } ?: DEFAULT_GROUP
                if (entry.kind != lastPackageKind || group != lastPackageGroup) {
                    // Package identity is normalised (trim + lowercase) in
                    // StableIds.packageId, so discovery must count the
                    // same normalised packages the load will write —
                    // case/space variants are ONE package, not two.
                    packageKeys += "${entry.kind}\u0001${StableIds.normalizedGroupName(group)}"
                    lastPackageKind = entry.kind
                    lastPackageGroup = group
                }
                when (entry.kind) {
                    ContentKind.CHANNEL -> channels++
                    ContentKind.FILM -> films++
                    ContentKind.SERIES -> {
                        episodeLines++
                        val base = entry.seriesTitle ?: entry.title
                        val key = if (base == lastSeriesBase && group == lastSeriesGroup) {
                            lastSeriesKey!!
                        } else {
                            md5Pair(base + "\u0001" + group).also {
                                lastSeriesBase = base
                                lastSeriesGroup = group
                                lastSeriesKey = it
                            }
                        }
                        seriesKeys += key
                    }
                }
                val total = channels + films + episodeLines
                if (total % 1000 == 0) onDiscovery(snapshot())
            }
        }
        return snapshot().also(onDiscovery)
    }

    /**
     * Pass 2, push-style. The reader is closed by this call.
     */
    fun forEachEntry(
        reader: BufferedReader,
        onEntry: (M3uEntry) -> Unit,
        onProgress: (Int) -> Unit = {},
    ): EntryStream {
        val stream = streamEntries(reader, onProgress)
        reader.use { for (entry in stream.sequence) onEntry(entry) }
        return stream
    }

    /**
     * Pass 2, pull-style. The caller owns the reader and must close it
     * after the loop (e.g. with `use`) — a forgotten `use` leaks the
     * file handle for the whole import.
     */
    fun streamEntries(reader: BufferedReader, onProgress: (Int) -> Unit = {}): EntryStream {
        val malformedRef = IntRef()
        val mediaPlaylistRef = BooleanRef()
        val sequence = sequence {
            var pending: PendingExtinf? = null
            var lastExtgrp: String? = null
            var sawHlsMarker = false
            var sawChannelExtinf = false
            var scanned = 0
            var line: String?
            while (true) {
                line = reader.readLine() ?: break
                val clean = line.trim().removePrefix("\uFEFF")
                scanned++
                if (scanned % 200 == 0) onProgress(scanned)
                if (clean.isEmpty()) continue
                // HLS markers are checked on every non-empty line first (§2).
                if (clean.startsWith("#EXT-X-STREAM-INF") ||
                    clean.startsWith("#EXT-X-TARGETDURATION") ||
                    clean.startsWith("#EXT-X-MEDIA-SEQUENCE")
                ) {
                    sawHlsMarker = true
                }
                when {
                    clean.startsWith("#EXTM3U") -> {
                        // A second #EXTM3U closes a pending entry (§2).
                        if (pending != null) {
                            malformedRef.value++
                            pending = null
                        }
                        // Any x-tvg-url in this header is ignored — no EPG (§7.3).
                    }
                    clean.startsWith("#EXTINF:") -> {
                        if (pending != null) malformedRef.value++
                        val (attrs, title) = splitExtinf(clean)
                        val groupFromExtgrp =
                            if (attrs["group-title"].isNullOrBlank()) lastExtgrp else null
                        lastExtgrp = null // consumed by this one entry only (§4.1)
                        if (attrs.isNotEmpty() || title.isNotEmpty()) sawChannelExtinf = true
                        pending = PendingExtinf(attrs, title, groupFromExtgrp)
                    }
                    clean.startsWith("#EXTGRP:") -> {
                        val grp = clean.removePrefix("#EXTGRP:").trim()
                        if (grp.isNotEmpty()) {
                            val p = pending
                            if (p != null && p.attrs["group-title"].isNullOrBlank()) {
                                pending = p.copy(extgrpGroup = grp)
                            } else if (p == null) {
                                lastExtgrp = grp
                            }
                        }
                        // Never kills the pending entry (§4.1).
                    }
                    clean.startsWith("#EXTVLCOPT") || clean.startsWith("#") -> {
                        // Ignored, never ends the pending entry (§4.2).
                    }
                    else -> {
                        // A URL line.
                        val p = pending
                        if (p != null) {
                            yield(p.toEntry(clean))
                            pending = null
                        } else if (looksLikeMediaUrl(clean)) {
                            yield(bareUrlEntry(clean))
                        }
                        // Otherwise: junk line, never an entry.
                    }
                }
            }
            if (pending != null) malformedRef.value++
            onProgress(scanned)
            // mediaPlaylist is true only with HLS markers AND no
            // channel-like #EXTINF (§7.1).
            mediaPlaylistRef.value = sawHlsMarker && !sawChannelExtinf
        }
        return EntryStream(sequence, malformedRef, mediaPlaylistRef)
    }

    /**
     * Small inputs / self-test ONLY. Never for a real import — it
     * materialises the whole list (skill §1, REVIEW R-12).
     */
    fun parse(reader: BufferedReader, onProgress: (Int) -> Unit = {}): ParseResult {
        val entries = ArrayList<M3uEntry>()
        val stream = forEachEntry(reader, { entries += it }, onProgress)
        return ParseResult(entries, stream.malformed, stream.mediaPlaylist)
    }

    /** Small-input overload of [parse] — self-test only. */
    fun parse(text: String): ParseResult = parse(BufferedReader(StringReader(text)))

    /** Splits an already-parsed list by the `kind` each entry already carries — never re-classifies (§5.5). */
    fun classify(entries: List<M3uEntry>): Classification = Classification(
        channels = entries.filter { it.kind == ContentKind.CHANNEL },
        films = entries.filter { it.kind == ContentKind.FILM },
        series = entries.filter { it.kind == ContentKind.SERIES },
    )

    // ------------------------------------------------------------------
    // #EXTINF — header vs title, attribute scan (skill §3)
    // ------------------------------------------------------------------

    private data class PendingExtinf(
        val attrs: Map<String, String>,
        val title: String,
        val extgrpGroup: String? = null,
    ) {
        fun toEntry(url: String): M3uEntry {
            val title = title.ifEmpty { attrs["tvg-name"] ?: "Sans titre" }
            val group = (attrs["group-title"]?.ifBlank { null } ?: extgrpGroup)
            val kind = classify(title, url, group)
            var seriesTitle: String? = null
            var season: Int? = null
            var episode: Int? = null
            if (kind == ContentKind.SERIES) {
                val (base, s, e) = extractEpisode(title)
                seriesTitle = base
                season = s
                episode = e
            }
            return M3uEntry(
                title = title,
                url = url,
                logo = attrs["tvg-logo"],
                group = group,
                tvgId = attrs["tvg-id"],
                kind = kind,
                seriesTitle = seriesTitle,
                season = season,
                episode = episode,
            )
        }
    }

    /**
     * Splits `#EXTINF:…` into (attributes, title). The title starts
     * after the FIRST comma OUTSIDE quotes (§3.1); attributes are
     * scanned from the HEADER only (§3.2).
     */
    internal fun splitExtinf(line: String): Pair<Map<String, String>, String> {
        var inQuotes = false
        var commaIndex = -1
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) {
                commaIndex = i
                break
            }
        }
        val header = if (commaIndex >= 0) line.substring(0, commaIndex) else line
        val title = if (commaIndex >= 0) line.substring(commaIndex + 1).trim() else ""
        return parseAttrs(header) to title
    }

    /**
     * Linear hand scan, no regex (§3.3, §9 — the freeze lesson).
     * Two passes over the header: quoted values first, then bare ones
     * (same precedence as the old two-regex version). Keys lower-cased,
     * first occurrence wins. A value without a closing quote is taken
     * to the end of the header — the entry is kept, never dropped.
     */
    internal fun parseAttrs(header: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        scanAttrs(header, quotedOnly = true, out)
        scanAttrs(header, quotedOnly = false, out)
        return out
    }

    private fun scanAttrs(header: String, quotedOnly: Boolean, out: MutableMap<String, String>) {
        var i = 0
        val n = header.length
        while (i < n) {
            // Skip non-key characters.
            while (i < n && !isKeyChar(header[i])) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && isKeyChar(header[i])) i++
            val rawKey = header.substring(keyStart, i)
            val key = if (rawKey.any { it in 'A'..'Z' }) rawKey.lowercase() else rawKey
            // Skip spaces/tabs, expect '='.
            while (i < n && (header[i] == ' ' || header[i] == '\t')) i++
            if (i >= n || header[i] != '=') continue
            i++
            while (i < n && (header[i] == ' ' || header[i] == '\t')) i++
            if (i >= n) break
            val c = header[i]
            if (c == '"' || c == '\'') {
                // Quoted value; the closing quote may be either kind.
                val close = if (c == '"') '"' else '\''
                val valueStart = i + 1
                var j = valueStart
                while (j < n && header[j] != close) j++
                // Unclosed quote: value runs to the end of the header.
                val value = header.substring(valueStart, j)
                if (quotedOnly) out.putIfAbsent(key, value)
                i = if (j < n) j + 1 else n
            } else {
                // Bare value: up to space / tab / quote / comma; must be non-empty.
                val valueStart = i
                while (i < n && header[i] != ' ' && header[i] != '\t' &&
                    header[i] != '"' && header[i] != '\'' && header[i] != ','
                ) i++
                if (i > valueStart && !quotedOnly) {
                    out.putIfAbsent(key, header.substring(valueStart, i))
                }
            }
        }
    }

    private fun isKeyChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

    // ------------------------------------------------------------------
    // Classification (skill §5) — order is the rule
    // ------------------------------------------------------------------

    fun classify(title: String, url: String, group: String?): ContentKind {
        val g = group?.lowercase().orEmpty()
        // 1. SERIES — group words OR an SxxExx pattern in the title.
        if (SERIES_WORDS.any { g.contains(it) } || hasSeriesEpisodePattern(title)) {
            return ContentKind.SERIES
        }
        // 2. FILM — group words OR a VOD file extension in the URL.
        if (FILM_WORDS.any { g.contains(it) }) return ContentKind.FILM
        val queryAt = url.indexOf('?')
        val pathEnd = if (queryAt >= 0) queryAt else url.length
        if (VOD_EXTS.any { endsWithIgnoreCase(url, pathEnd, it) }) return ContentKind.FILM
        // 3. Otherwise — live stream, no file extension.
        return ContentKind.CHANNEL
    }

    /**
     * Manual equivalent of the classification regex `(?i)s\d{1,2}e\d{1,3}`
     * (contains, no word boundary) — the regex engine was a per-title
     * hot spot in both import passes. Semantics are identical: an 's',
     * 1-2 ASCII digits, an 'e', then 1-3 ASCII digits, anywhere.
     */
    private fun hasSeriesEpisodePattern(title: String): Boolean {
        var i = 0
        while (i < title.length) {
            val c = title[i]
            if (c == 's' || c == 'S') {
                var j = i + 1
                var seasonDigits = 0
                while (j < title.length && seasonDigits < 2 && title[j] in '0'..'9') {
                    j++
                    seasonDigits++
                }
                if (seasonDigits > 0 && j < title.length &&
                    (title[j] == 'e' || title[j] == 'E')
                ) {
                    var k = j + 1
                    var episodeDigits = 0
                    while (k < title.length && episodeDigits < 3 && title[k] in '0'..'9') {
                        k++
                        episodeDigits++
                    }
                    if (episodeDigits > 0) return true
                }
            }
            i++
        }
        return false
    }

    private fun endsWithIgnoreCase(value: String, endExclusive: Int, suffix: String): Boolean {
        if (endExclusive < suffix.length) return false
        val start = endExclusive - suffix.length
        for (i in suffix.indices) {
            if (!value[start + i].equals(suffix[i], ignoreCase = true)) return false
        }
        return true
    }

    /** Only for SERIES entries (§5.4). */
    private fun extractEpisode(title: String): Triple<String, Int?, Int?> {
        val match = SERIES_EPISODE_FULL.find(title) ?: return Triple(title, null, null)
        var base = title.substring(0, match.range.first).trim()
        if (base.endsWith("-") || base.endsWith(":")) base = base.dropLast(1).trim()
        if (base.isEmpty()) base = title
        val season = match.groupValues[1].toIntOrNull()
        val episode = match.groupValues[2].toIntOrNull()
        return Triple(base, season, episode)
    }

    // ------------------------------------------------------------------
    // Bare URLs (skill §6)
    // ------------------------------------------------------------------

    private fun looksLikeMediaUrl(line: String): Boolean {
        if (URL_LIKE.containsMatchIn(line)) return true
        // Bare path / file name: no spaces, no markup — an HTML error
        // page must never become entries.
        if (line.contains(' ') || line.contains('<') || line.contains('>')) return false
        val beforeQuery = line.substringBefore('?')
        return VIDEO_EXTS.any { beforeQuery.endsWith(it, ignoreCase = true) } ||
            beforeQuery.endsWith(".m3u", ignoreCase = true) ||
            beforeQuery.endsWith(".m3u8", ignoreCase = true) ||
            beforeQuery.contains("get.php", ignoreCase = true)
    }

    private fun bareUrlEntry(url: String): M3uEntry {
        val title = titleFromUrl(url)
        return M3uEntry(
            title = title,
            url = url,
            logo = null,
            group = null, // falls back to «Sans groupe» at import (§3.5)
            tvgId = null,
            kind = classify(title, url, null),
        )
    }

    private fun titleFromUrl(url: String): String {
        val file = url.substringAfterLast('/').substringBefore('?')
        val base = if (file.contains('.')) file.substringBeforeLast('.') else file
        val title = base.replace("%20", " ").replace('_', ' ').trim()
        return title.ifEmpty { url }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Any http(s) URL may be a playlist — the extension never decides (§7.2). */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.trim().lowercase()
        return u.startsWith("http://") || u.startsWith("https://")
    }

    /** The default package name. The list name is never used as a package name (§3.5). */
    const val DEFAULT_GROUP: String = "Sans groupe"

    private data class LongPair(val hi: Long, val lo: Long)

    /**
     * MD5-128 of (series title, group) folded into two Longs — ~32 bytes
     * per series instead of the titles (§10). The 0x01 separator keeps
     * ("AB", "C") distinct from ("A", "BC").
     */
    private val md5Local = ThreadLocal.withInitial { MessageDigest.getInstance("MD5") }

    private fun md5Pair(input: String): LongPair {
        val digest = md5Local.get().digest(input.toByteArray(Charsets.UTF_8))
        var hi = 0L
        var lo = 0L
        for (i in 0 until 8) hi = (hi shl 8) or (digest[i].toLong() and 0xFF)
        for (i in 8 until 16) lo = (lo shl 8) or (digest[i].toLong() and 0xFF)
        return LongPair(hi, lo)
    }
}
