package com.aurumtv.app.data

import java.io.BufferedReader
import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Import identity / discovery regressions (2026-12-02 owner report:
 * 15-minute load ending in «Import incomplet»).
 *
 * - Movie packages are stored under the canonical kind FILM.
 * - Duplicate URLs and duplicate S/E entries are kept as separate
 *   rows with deterministic occurrence identities; occurrence 0 keeps
 *   the legacy id so favourites/history keep resolving.
 * - Package identity is normalised (trim + lowercase) in discovery
 *   exactly as in the load, so case/space variants count once.
 */
class ImportIdentityTest {

    @Test
    fun `first duplicate keeps legacy id, later copies get distinct ids`() {
        val url = "http://example.invalid/live/1.ts"
        val first = StableIds.channelId("profile", url)
        assertEquals(first, StableIds.channelId("profile", url, 0))
        val second = StableIds.channelId("profile", url, 1)
        val third = StableIds.channelId("profile", url, 2)
        assertNotEquals(first, second)
        assertNotEquals(second, third)
        // Deterministic across imports of the same list.
        assertEquals(second, StableIds.channelId("profile", url, 1))
        // Movies share the channel identity scheme (separate table).
        assertEquals(first, StableIds.movieId("profile", url))
        assertEquals(second, StableIds.movieId("profile", url, 1))
    }

    @Test
    fun `occurrence tracker counts per base id`() {
        val tracker = DuplicateOccurrences()
        val a = StableIds.channelId("p", "http://example.invalid/a.ts")
        val b = StableIds.channelId("p", "http://example.invalid/b.ts")
        assertEquals(0, tracker.next(a))
        assertEquals(0, tracker.next(b))
        assertEquals(1, tracker.next(a))
        assertEquals(2, tracker.next(a))
        assertEquals(1, tracker.next(b))
    }

    @Test
    fun `duplicate episode entries get distinct ids`() {
        val seriesId = StableIds.seriesId("p", "Show", "Series")
        val first = StableIds.episodeId(seriesId, 1, 1)
        assertEquals(first, StableIds.episodeId(seriesId, 1, 1, 0))
        assertNotEquals(first, StableIds.episodeId(seriesId, 1, 1, 1))
        assertEquals(
            StableIds.episodeId(seriesId, 1, 1, 1),
            StableIds.episodeId(seriesId, 1, 1, 1),
        )
    }

    @Test
    fun `package identity normalises case and spaces`() {
        assertEquals(
            StableIds.packageId("p", "FILM", "Films"),
            StableIds.packageId("p", "FILM", " films "),
        )
        assertEquals("films", StableIds.normalizedGroupName(" Films "))
    }

    @Test
    fun `discovery counts duplicates and normalised packages exactly`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 group-title="Films",Movie One
            http://example.invalid/movie/1.mp4
            #EXTINF:-1 group-title=" films ",Movie One Again
            http://example.invalid/movie/1.mp4
            #EXTINF:-1 group-title="Series",Show S01E01
            http://example.invalid/series/1.mp4
            #EXTINF:-1 group-title="SERIES",Show S01E01
            http://example.invalid/series/1b.mp4
            #EXTINF:-1 group-title="Live",Channel One
            http://example.invalid/live/1.ts
            #EXTINF:-1 group-title="Live",Channel One Again
            http://example.invalid/live/1.ts
        """.trimIndent()
        val discovery = M3uParser.discover(BufferedReader(StringReader(text)))
        assertEquals(2, discovery.channels)
        assertEquals(2, discovery.films)
        // Same series title in case-variant groups: series identity
        // keeps the raw group (stable ids), so two series rows.
        assertEquals(2, discovery.series)
        // Packages: FILM/films + SERIES/series + CHANNEL/live = 3.
        assertEquals(3, discovery.packages)
        assertEquals(6, discovery.totalEntries)
        assertEquals(0, discovery.malformed)
        assertEquals(2, discovery.episodes)
        assertEquals(
            mapOf("CHANNEL" to 1, "FILM" to 1, "SERIES" to 1),
            discovery.packagesByKind,
        )
        // Per-package expected rows: duplicates kept, normalised group.
        assertEquals(2, discovery.packageEntryCounts["FILM\u0001films"])
        assertEquals(2, discovery.packageEntryCounts["CHANNEL\u0001live"])
        assertEquals(2, discovery.packageEntryCounts["SERIES\u0001series"])
    }

    @Test
    fun `overlapped discovery counter matches file discovery exactly`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 group-title="Films",Movie One
            http://example.invalid/movie/1.mp4
            #EXTINF:-1 group-title="Series",Show S01E01
            http://example.invalid/series/1.mp4
            #EXTINF:-1 group-title="Series",Show S01E01
            http://example.invalid/series/1b.mp4
            #EXTINF:-1 group-title="Live",Channel One
            http://example.invalid/live/1.ts
            #EXTINF:-1 group-title="Live",Orphan
        """.trimIndent()
        val fromFile = M3uParser.discover(BufferedReader(StringReader(text)))
        val counter = M3uParser.DiscoveryCounter()
        text.lineSequence().forEach { counter.acceptLine(it) }
        assertEquals(fromFile, counter.finish())
    }

    @Test
    fun `classification keeps FILM canonical kind`() {
        assertEquals(
            M3uParser.ContentKind.FILM,
            M3uParser.classify("Movie", "http://example.invalid/m/1.mp4", "Films"),
        )
        assertEquals("FILM", M3uParser.ContentKind.FILM.dbValue)
        assertEquals(
            "FILM",
            M3uParser.ContentKind.canonicalDbValue(
                M3uParser.ContentKind.LEGACY_FILM_ALIAS,
            ),
        )
    }
}
