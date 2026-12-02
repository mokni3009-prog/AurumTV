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
        "ts", "mp4", "m4v", "mkv", "avi", "mov", "webm", "flv",
        "mp3", "aac", "ogg", "opus", "wav", "flac",
    )
    val extension = lastSegment.substringAfterLast('.', "")
    val isHttp = lower.startsWith("http://") || lower.startsWith("https://")
    if (isLive && isHttp && extension !in progressiveExtensions) {
        return PlaybackMimeKind.HLS
    }
    return PlaybackMimeKind.UNKNOWN
}
