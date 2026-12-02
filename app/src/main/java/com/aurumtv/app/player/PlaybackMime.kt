package com.aurumtv.app.player

internal enum class PlaybackMimeKind { HLS, DASH, UNKNOWN }

private val progressiveExtensions = setOf(
    "ts", "m2ts", "mts", "raw", "mp4", "m4v", "mkv", "avi", "mov",
    "webm", "flv", "vob", "ogv", "3gp", "wmv", "asf", "mpg", "mpeg",
    "divx", "rm", "vvc", "h266", "cmfv", "cmfa", "mp3", "aac", "ogg", "opus", "wav", "flac", "m4a",
)

private fun hasExplicitProgressiveOutput(queryValues: List<String>): Boolean =
    queryValues.any {
        it == "ts" || it == "mpegts" || it == "raw" ||
            it.endsWith(".ts") || it.endsWith(".raw")
    }

/**
 * Container routing hint for ExoPlayer. The path/query are inspected
 * structurally (never "contains m3u8 anywhere"): a manifest extension
 * in the path, an explicit type/output query value, or an
 * extension-less live HTTP URL (the get.php shape playlists serve)
 * routes to HLS/DASH; known progressive extensions stay progressive.
 * The URL itself is never logged or reported.
 */
internal fun playbackMimeKind(url: String, isLive: Boolean): PlaybackMimeKind {
    val lower = url.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    val query = lower.substringAfter('?', "").substringBefore('#')
    val lastSegment = path.substringAfterLast('/')
    if (lastSegment.endsWith(".m3u8") || path.contains(".m3u8/")) {
        return PlaybackMimeKind.HLS
    }
    if (lastSegment.endsWith(".mpd") || path.contains(".mpd/")) {
        return PlaybackMimeKind.DASH
    }
    val queryValues = query.split('&').map { it.substringAfter('=', "") }
    if (queryValues.any { it == "m3u8" || it.endsWith(".m3u8") }) {
        return PlaybackMimeKind.HLS
    }
    // Explicit progressive output (get.php?output=ts shape): the body
    // is a raw TS/other container, never a playlist. Routing it to
    // HLS first guarantees a manifest parse failure + a wasted
    // provider connection before reinterpretation (field 2026-12-02).
    if (hasExplicitProgressiveOutput(queryValues)) {
        return PlaybackMimeKind.UNKNOWN
    }
    if (queryValues.any { it == "mpd" || it.endsWith(".mpd") }) {
        return PlaybackMimeKind.DASH
    }
    val extension = lastSegment.substringAfterLast('.', "")
    val isHttp = lower.startsWith("http://") || lower.startsWith("https://")
    if (isLive && isHttp && extension !in progressiveExtensions) {
        return PlaybackMimeKind.HLS
    }
    return PlaybackMimeKind.UNKNOWN
}

/**
 * One bounded reinterpretation after a manifest/container parse error.
 * Extension-less live URLs are initially routed to HLS; if the provider
 * actually returns a progressive TS/other container, Media3 reports
 * 3002/3004 and the same engine retries once without a forced MIME so
 * its extractors can sniff the real container. Conversely, an unknown
 * live HTTP item that fails container parsing retries once as HLS.
 * The same applies to extension-less VOD over HTTP (field
 * 2026-12-02: UNKNOWN mime, 3003, reinterpreted=false, then a
 * prepare-timeout give-up): progressive sniffing already failed, so
 * one bounded HLS retry is the remaining interpretation. VOD with a
 * known progressive extension or explicit progressive output query
 * is never reinterpreted. Explicit .m3u8/.mpd items are never
 * reinterpreted.
 */
internal fun reinterpretedMimeKind(
    url: String,
    isLive: Boolean,
    current: PlaybackMimeKind,
    errorCode: Int,
): PlaybackMimeKind? {
    val manifestError = errorCode == 3002 || errorCode == 3004
    val containerError = errorCode == 3001 || errorCode == 3003
    val lower = url.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    val explicitManifest = path.endsWith(".m3u8") || path.contains(".m3u8/") ||
        path.endsWith(".mpd") || path.contains(".mpd/")
    val query = lower.substringAfter('?', "").substringBefore('#')
    val queryValues = query.split('&').map { it.substringAfter('=', "") }
    val extension = path.substringAfterLast('/').substringAfterLast('.', "")
    val isHttp = lower.startsWith("http://") || lower.startsWith("https://")
    val vodMayBeHls = !isLive && extension !in progressiveExtensions &&
        !hasExplicitProgressiveOutput(queryValues)
    return when {
        manifestError && current != PlaybackMimeKind.UNKNOWN && !explicitManifest ->
            PlaybackMimeKind.UNKNOWN
        containerError && current == PlaybackMimeKind.UNKNOWN && isHttp &&
            (isLive || vodMayBeHls) ->
            PlaybackMimeKind.HLS
        else -> null
    }
}

/**
 * Remembered reinterpretation verdicts, keyed by the existing
 * SHA-256 source hash (never the URL). Extension-less live URLs are
 * guessed HLS first; when the body proves progressive (or the
 * reverse), preview -> full player and retries in this process go
 * straight to the proven container instead of re-opening the source
 * for a doomed manifest probe (connection-limit providers refuse
 * the extra opens). In-process only, bounded, enum values only.
 */
internal object MimeVerdictMemory {
    private const val MAX_ENTRIES = 64
    private val verdicts = LinkedHashMap<String, PlaybackMimeKind>()

    @Synchronized
    fun remember(sourceKey: String, kind: PlaybackMimeKind) {
        verdicts.remove(sourceKey)
        verdicts[sourceKey] = kind
        while (verdicts.size > MAX_ENTRIES) {
            verdicts.remove(verdicts.keys.first())
        }
    }

    @Synchronized
    fun recall(sourceKey: String): PlaybackMimeKind? = verdicts[sourceKey]

    @Synchronized
    fun clearForTest() = verdicts.clear()
}

/** Initial routing: a remembered verdict beats the URL-shape guess. */
internal fun initialMimeKind(
    url: String,
    isLive: Boolean,
    remembered: PlaybackMimeKind?,
): PlaybackMimeKind = remembered ?: playbackMimeKind(url, isLive)

/**
 * Generic URL-shape class for diagnostics: manifest / progressive /
 * none / other. Category only — never the URL, host, or file name.
 * Distinguishes a 3003 on a known progressive container (genuinely
 * unsupported) from extension-less VOD that may be HLS.
 */
internal fun extensionClass(url: String): String {
    val path = url.lowercase().substringBefore('?').substringBefore('#')
    val lastSegment = path.substringAfterLast('/')
    if (lastSegment.endsWith(".m3u8") || path.contains(".m3u8/") ||
        lastSegment.endsWith(".mpd") || path.contains(".mpd/")
    ) return "manifest"
    val extension = lastSegment.substringAfterLast('.', "")
    return when {
        extension.isEmpty() -> "none"
        extension in progressiveExtensions -> "progressive"
        else -> "other"
    }
}
