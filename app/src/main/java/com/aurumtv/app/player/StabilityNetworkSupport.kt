package com.aurumtv.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Optional stability network support, retained but not executed
 * direct in this build.
 *
 * Owner privacy rule (2026-12-02): the stream server must not see
 * the device IP/MAC, and no feature is cancelled. Hiding the source
 * IP from a destination requires an intermediary/VPN/proxy, which
 * the owner has not chosen yet. Until then, optional requests that
 * would reveal the connection source IP to additional parties
 * (adjacent prefetch, CDN probes, key-reachability checks) perform
 * no network egress. Their policies, registry entries and monitor
 * slots remain, classified partial — not cancelled, not present.
 *
 * Core playback of the user-selected stream, playlist import,
 * update checks and error reporting still connect direct in this
 * build, so those destinations inherently see the connection
 * source IP. This file must never claim otherwise.
 *
 * MAC: never collected or sent by the app. No code here (or in the
 * report/header paths) reads a MAC address.
 */
internal object StabilityNetworkSupport {

    /** Local-only metered check (#63); reads no IP/MAC, sends nothing. */
    fun isMetered(context: Context): Boolean {
        val connectivity =
            context.getSystemService(ConnectivityManager::class.java)
                ?: return true
        val capabilities = connectivity.activeNetwork
            ?.let { connectivity.getNetworkCapabilities(it) }
            ?: return true
        return capabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
        ) != true
    }

    /**
     * #64/#66/#77/#89 + #90 CDN probe/fastest-edge: retained,
     * suspended direct pending intermediary choice. No request.
     */
    fun probeAlternates(
        context: Context,
        urls: List<String>,
        engine: String,
    ): StabilityMissingPolicy.ProbeResult? = null

    /**
     * #14/#15/#147 adjacent/fast-zap preload and segment prefetch:
     * retained, suspended direct pending intermediary choice.
     * No request; the metered gate (#63) stays local-only.
     */
    fun prefetchAdjacent(
        context: Context,
        urls: List<String>,
        bufferedMs: Long,
        engine: String,
    ) {
        // Intentionally no network egress in this build.
    }

    /**
     * #214/#195 key reachability/refetch check: retained, suspended
     * direct pending intermediary choice. No request. The selected
     * stream's own key fetch by the playing engine is core playback,
     * not this optional check.
     */
    fun checkKeyReachability(
        context: Context,
        manifestUrl: String,
        manifest: String,
        engine: String,
    ): Boolean? = null
}
