package com.aurumtv.app.player

import android.app.ActivityManager
import android.content.Context

/**
 * Automatic buffer sizing (owner 2026-12-03): synced to device
 * memory class and live/VOD, no manual size setting, no ABR or
 * quality switching, single connection. mpv additionally grows
 * its cache at runtime when it pauses for cache, within bounds.
 */
object AutoBuffer {
    private const val MIN_MS = 5_000L
    private const val LIVE_MAX_MS = 30_000L
    private const val VOD_MAX_MS = 50_000L
    const val MPV_MAX_CACHE_SECS = 60.0

    fun targetMs(memoryClassMiB: Int, isLive: Boolean): Long {
        val base = memoryClassMiB.coerceAtLeast(0) * 125L
        return base.coerceIn(MIN_MS, if (isLive) LIVE_MAX_MS else VOD_MAX_MS)
    }

    fun targetMs(context: Context, isLive: Boolean): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        return targetMs(am?.memoryClass ?: 128, isLive)
    }

    /** VLC network-caching: bounded slice of the target. */
    fun vlcCachingMs(context: Context, isLive: Boolean): Int =
        (targetMs(context, isLive) / 6).toInt().coerceIn(1_500, 5_000)

    /** mpv demuxer byte cap from device memory class. */
    fun mpvMaxBytes(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        val mib = (am?.memoryClass ?: 128).toLong()
        return (mib * 1024L * 1024L / 2).coerceIn(
            64L * 1024 * 1024, 384L * 1024 * 1024,
        )
    }

    /** Runtime growth step for mpv on paused-for-cache. */
    fun grownCacheSecs(currentSecs: Double): Double =
        (currentSecs * 1.25).coerceAtMost(MPV_MAX_CACHE_SECS)
}
