package com.aurumtv.app.player

/**
 * Pure policy for the owner's 31 missing-feature decisions
 * (2026-12-02). No URL, name or account value is stored, logged or
 * reported here; callers pass only shapes/counts/timings out.
 * Duplicated CDN-probe decisions share this one implementation.
 */
object StabilityMissingPolicy {

    /** #63: never prefetch/probe-prefetch on a metered network. */
    fun prefetchAllowed(metered: Boolean, lowMemory: Boolean): Boolean =
        !metered && !lowMemory

    /** #15: smart prefetch is bounded to 1..3 segments. */
    fun segmentPrefetchCount(bufferedMs: Long, metered: Boolean): Int = when {
        metered -> 0
        bufferedMs >= 30_000L -> 4
        bufferedMs >= 20_000L -> 3
        bufferedMs >= 10_000L -> 2
        bufferedMs >= 4_000L -> 1
        else -> 0
    }

    /** #14/#147: previous and next indices only, never the current. */
    fun adjacentIndices(current: Int, size: Int): List<Int> =
        listOf(current - 1, current + 1).filter { it in 0 until size }

    data class ProbeResult(
        val index: Int,
        val httpCode: Int,
        val elapsedMs: Long,
    ) {
        val usable: Boolean get() = httpCode in 200..299 && httpCode != 884
    }

    /** #64/#66/#77/#89 once + #90: fastest usable edge, 884 never. */
    fun fastestProbe(results: List<ProbeResult>): ProbeResult? =
        results.filter { it.usable }.minByOrNull { it.elapsedMs }

    /**
     * First variant URI from an HLS master playlist, in playlist
     * order (no automatic quality selection), or null for a media
     * playlist. Pure shape parsing: the returned URI is used only
     * for the prefetch request, never logged/reported.
     */
    fun hlsVariantUri(playlist: String): String? {
        var pendingVariant = false
        for (rawLine in playlist.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pendingVariant = true
                pendingVariant && line.isNotEmpty() && !line.startsWith("#") ->
                    return line
            }
        }
        return null
    }

    /** First [count] segment URIs from an HLS media playlist. */
    fun hlsSegmentUris(playlist: String, count: Int): List<String> {
        if (count <= 0) return emptyList()
        return playlist.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(count)
            .toList()
    }



}
