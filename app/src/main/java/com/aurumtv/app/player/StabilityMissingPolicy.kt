package com.aurumtv.app.player

import java.net.URI
import kotlin.math.abs

/**
 * Pure policy for the owner's 31 missing-feature decisions
 * (2026-12-02). No URL, name or account value is stored, logged or
 * reported here; callers pass only shapes/counts/timings out.
 * Duplicated CDN-probe decisions share this one implementation.
 */
internal object StabilityMissingPolicy {

    /** #63: never prefetch/probe-prefetch on a metered network. */
    fun prefetchAllowed(metered: Boolean, lowMemory: Boolean): Boolean =
        !metered && !lowMemory

    /** #15: smart prefetch is bounded to 1..3 segments. */
    fun segmentPrefetchCount(bufferedMs: Long, metered: Boolean): Int = when {
        metered -> 0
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

    enum class AlternateKind { HLS, TS, HOST, ORIGIN, OTHER }

    /** #91/#92/#93/#215 classification of a supplied alternate. */
    fun alternateKind(primaryUrl: String, alternateUrl: String): AlternateKind {
        val primary = runCatching { URI(primaryUrl) }.getOrNull()
        val alternate = runCatching { URI(alternateUrl) }.getOrNull()
        val path = alternate?.path?.lowercase().orEmpty()
        return when {
            path.endsWith(".m3u8") -> AlternateKind.HLS
            path.endsWith(".ts") -> AlternateKind.TS
            primary != null && alternate != null &&
                !primary.host.equals(alternate.host, ignoreCase = true) ->
                AlternateKind.HOST
            primary != null && alternate != null &&
                primary.scheme != alternate.scheme -> AlternateKind.ORIGIN
            else -> AlternateKind.OTHER
        }
    }

    /**
     * #177 client-side CDN rewrite. Only the authority of an already
     * supplied alternate is used; path/query are preserved on-device
     * and the result is never reported. Returns null when either URL
     * is not an absolute HTTP(S) URL with a host.
     */
    fun rewriteAuthority(url: String, alternateUrl: String): String? {
        val source = runCatching { URI(url) }.getOrNull() ?: return null
        val alternate = runCatching { URI(alternateUrl) }.getOrNull() ?: return null
        if (source.scheme !in setOf("http", "https") ||
            alternate.scheme !in setOf("http", "https") ||
            source.host == null || alternate.host == null
        ) return null
        return URI(
            alternate.scheme,
            source.userInfo,
            alternate.host,
            alternate.port,
            source.path,
            source.query,
            source.fragment,
        ).toString()
    }

    data class HlsFeatures(
        val contentSteering: Boolean = false,
        val interstitials: Boolean = false,
        val programDateTime: Boolean = false,
        val aes128: Boolean = false,
        val keyRotation: Boolean = false,
        val keyPreloadHint: Boolean = false,
        val partialSegments: Boolean = false,
        val mediaSequence: Long? = null,
        val segmentCount: Int = 0,
    )

    /** Generic feature detection from playlist tag shapes only. */
    fun detectHlsFeatures(playlist: String): HlsFeatures {
        val keyUris = Regex("""#EXT-X-KEY:[^\n]*URI="([^"]+)"""")
            .findAll(playlist).map { it.groupValues[1] }.toSet()
        return HlsFeatures(
            contentSteering = playlist.contains("#EXT-X-CONTENT-STEERING:"),
            interstitials = playlist.contains("#EXT-X-DATERANGE:") &&
                playlist.contains("CLASS=\"com.apple.hls.interstitial\""),
            programDateTime = playlist.contains("#EXT-X-PROGRAM-DATE-TIME:"),
            aes128 = playlist.contains("METHOD=AES-128"),
            keyRotation = keyUris.size > 1,
            keyPreloadHint = Regex(
                """#EXT-X-PRELOAD-HINT:[^\n]*TYPE=KEY\b""",
            ).containsMatchIn(playlist),
            partialSegments = playlist.contains("#EXT-X-PART:"),
            mediaSequence = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""")
                .find(playlist)?.groupValues?.get(1)?.toLongOrNull(),
            segmentCount = Regex("""(?m)^#EXTINF:""").findAll(playlist).count(),
        )
    }

    /**
     * #188 live-edge drift: PDT of the newest segment plus its
     * duration, compared with NTP-corrected wall time. Positive =
     * behind live edge. Null when inputs are not knowable.
     */
    fun liveEdgeDriftMs(
        newestSegmentPdtEpochMs: Long?,
        newestSegmentDurationMs: Long,
        wallClockEpochMs: Long,
        ntpOffsetMs: Long,
    ): Long? {
        val pdt = newestSegmentPdtEpochMs ?: return null
        if (newestSegmentDurationMs < 0) return null
        return (wallClockEpochMs + ntpOffsetMs) - (pdt + newestSegmentDurationMs)
    }

    /** #189: resync only after a rebuffer and only on real drift. */
    fun shouldResyncLiveEdge(
        rebuffered: Boolean,
        driftMs: Long?,
        targetOffsetMs: Long,
    ): Boolean = rebuffered && driftMs != null &&
        driftMs > maxOf(targetOffsetMs * 2, targetOffsetMs + 5_000L)

    /** #191: pre-renew inside the final quarter / last 60 s. */
    fun shouldPreRenewLicense(remainingMs: Long, totalMs: Long): Boolean =
        remainingMs in 0..60_000L ||
            (totalMs > 0 && remainingMs in 0..(totalMs / 4))

    /** #192: bounded DRM session recovery, never a retry storm. */
    fun drmRecoveryAllowed(attempt: Int, permanent: Boolean): Boolean =
        !permanent && attempt in 0 until 2

    /** #215: alternate origins must share sequence/PDT alignment. */
    fun originsAligned(
        primarySequence: Long?,
        alternateSequence: Long?,
        primaryPdtEpochMs: Long?,
        alternatePdtEpochMs: Long?,
        toleranceMs: Long = 2_000L,
    ): Boolean {
        val sequenceOk = primarySequence == null || alternateSequence == null ||
            abs(primarySequence - alternateSequence) <= 1L
        val pdtOk = primaryPdtEpochMs == null || alternatePdtEpochMs == null ||
            abs(primaryPdtEpochMs - alternatePdtEpochMs) <= toleranceMs
        return sequenceOk && pdtOk &&
            (primarySequence != null || primaryPdtEpochMs != null)
    }

    /** #148-151 measured stats snapshot; -1 means not exposed. */
    data class StatsSnapshot(
        val downloadBitsPerSecond: Long = -1L,
        val bufferedMs: Long = -1L,
        val droppedFrames: Int = -1,
        val width: Int = -1,
        val height: Int = -1,
        val frameRate: Float = -1f,
        val engine: String = "none",
        val capturedAtMs: Long = 0L,
    )
}
