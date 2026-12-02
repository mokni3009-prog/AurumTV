package com.aurumtv.app.player

internal enum class PlaybackMimeKind { HLS, DASH, UNKNOWN }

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
    if (queryValues.any { it == "mpd" || it.endsWith(".mpd") }) {
        return PlaybackMimeKind.DASH
    }
    val progressiveExtensions = setOf(
        "ts", "m2ts", "mts", "raw", "mp4", "m4v", "mkv", "avi", "mov",
        "webm", "flv", "vob", "ogv", "3gp", "wmv", "asf", "mpg", "mpeg",
        "divx", "rm", "vvc", "h266", "cmfv", "cmfa", "mp3", "aac", "ogg", "opus", "wav", "flac", "m4a",
    )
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
 * Explicit .m3u8/.mpd items are never reinterpreted.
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
    return when {
        manifestError && current != PlaybackMimeKind.UNKNOWN && !explicitManifest ->
            PlaybackMimeKind.UNKNOWN
        containerError && current == PlaybackMimeKind.UNKNOWN && isLive &&
            (lower.startsWith("http://") || lower.startsWith("https://")) ->
            PlaybackMimeKind.HLS
        else -> null
    }
}
