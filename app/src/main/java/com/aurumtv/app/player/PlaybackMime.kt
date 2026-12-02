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
    // provider connection (field 2026-12-02).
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

/** Generic URL-shape class for generic reports; never the URL. */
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
