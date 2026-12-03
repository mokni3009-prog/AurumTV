package com.aurumtv.app.player

internal enum class ExoDataSourceRoute { UPSTREAM, CACHE }

/**
 * Timeshift disk-cache routing for ExoPlayer.
 *
 * A live HLS manifest must never be served from the disk cache: it is a
 * sliding-window document, and a cached copy makes the playlist tracker
 * reload the same stale window until it reports the playlist stuck
 * (field 2026-12-03: errorCode 1000, no tracks/buffer/first frame, no
 * load error because the cached manifest load "succeeded"). HLS media
 * segments may use the cache. Non-HLS live streams bypass it entirely
 * (their manifest/body is likewise a live document); VOD may cache.
 */
internal fun exoDataSourceRoute(
    isManifest: Boolean,
    isLive: Boolean,
    isHls: Boolean,
    cacheEnabled: Boolean,
): ExoDataSourceRoute = when {
    !cacheEnabled -> ExoDataSourceRoute.UPSTREAM
    isManifest -> ExoDataSourceRoute.UPSTREAM
    isLive && !isHls -> ExoDataSourceRoute.UPSTREAM
    else -> ExoDataSourceRoute.CACHE
}

/**
 * Cache-key material before hashing. Live segment keys are scoped to
 * one engine session + prepare generation so a segment cached by an
 * earlier session/attempt (or a previous app run) can never be served
 * as if it were current live media. VOD keys stay stable.
 */
internal fun exoCacheKeyMaterial(
    raw: String,
    isLive: Boolean,
    sessionId: String,
    generation: Long,
): String = if (isLive) "$sessionId:$generation:$raw" else raw
