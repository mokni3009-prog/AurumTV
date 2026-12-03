package com.aurumtv.app.player

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.aurumtv.app.report.LiveStabilityProbe
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request

/**
 * Optional stability network support.
 *
 * Owner decision (2026-12-02 23:31): CDN probing and adjacent /
 * segment prefetch are kept and ACTIVE in this build. They run only
 * on an unmetered network and only when the device is not in a
 * low-memory state (#63). Requests use normal device networking/DNS
 * and carry the per-playlist User-Agent (VLC default). One attempt only: no automatic
 * retry, and HTTP 884/885 is a refusal, never a usable edge.
 *
 * Privacy: stream URLs are used solely to make the request the
 * feature exists for. They are never stored, logged or reported;
 * the stability monitor receives technique IDs + engine name only.
 * No MAC address is read or sent. Requests are sequential: one
 * normal connection at a time, no multipath/concurrent fetching.
 */
internal object StabilityNetworkSupport {

    private const val MAX_PREFETCH_URLS = 2
    private const val MANIFEST_CAP_BYTES = 256 * 1024
    private const val SEGMENT_CAP_BYTES = 512 * 1024

    private val CDN_TECHNIQUES = listOf(64, 66, 77, 89, 90)

    /**
     * One shared client so DNS/TLS/connection warming from a probe or
     * prefetch is reused by the next request to the same edge.
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(
                    request.newBuilder()
                        .header(
                            "User-Agent",
                            request.header("User-Agent")
                                ?: com.aurumtv.app.VlcUserAgent.value,
                        )
                        .header("Accept", "*/*")
                        .build(),
                )
            }
            .build()
    }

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

    private fun isLowMemory(context: Context): Boolean {
        val activityManager =
            context.getSystemService(ActivityManager::class.java)
                ?: return true
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        return info.lowMemory
    }

    private data class FetchResult(
        val httpCode: Int,
        val elapsedMs: Long,
        val body: ByteArray,
        val contentType: String,
    ) {
        val usable: Boolean
            get() = httpCode in 200..299 && httpCode != 884 && httpCode != 885
    }

    /**
     * One bounded GET. Returns null on any transport failure; the
     * caller treats that as "not usable", never as a retry signal.
     */
    private fun fetch(
        url: String,
        capBytes: Int,
        rangeBytes: Int? = null,
        userAgent: String? = null,
    ): FetchResult? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        if (httpUrl.scheme != "http" && httpUrl.scheme != "https") return null
        val request = Request.Builder()
            .url(httpUrl)
            .apply {
                if (!userAgent.isNullOrBlank()) {
                    header("User-Agent", userAgent)
                }
                if (rangeBytes != null) {
                    header("Range", "bytes=0-${rangeBytes - 1}")
                }
            }
            .build()
        val startedNs = System.nanoTime()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.byteStream()?.use { stream ->
                    val buffer = ByteArray(capBytes)
                    var total = 0
                    while (total < capBytes) {
                        val read = stream.read(buffer, total, capBytes - total)
                        if (read < 0) break
                        total += read
                    }
                    buffer.copyOf(total)
                } ?: ByteArray(0)
                FetchResult(
                    httpCode = response.code,
                    elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L,
                    body = body,
                    contentType = response.header("Content-Type").orEmpty(),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun markCdnActive(context: Context, engine: String) {
        for (technique in CDN_TECHNIQUES) {
            LiveStabilityProbe.markActive(context, technique, engine)
        }
    }

    private fun markCdnVerified(context: Context, engine: String) {
        for (technique in CDN_TECHNIQUES) {
            LiveStabilityProbe.markVerified(context, technique, engine)
        }
    }

    /**
     * #14/#15/#147 adjacent/fast-zap preload and segment prefetch,
     * with the CDN probe (#64/#66/#77/#89/#90) measured on the same
     * manifest/direct fetch so no extra request is made. For HLS the
     * first variant's first segments are prefetched
     * (bounded bytes); for a direct stream the bounded prefix fetch
     * is the prefetch. Metered/low-memory gate (#63) blocks egress.
     */
    fun prefetchAdjacent(
        context: Context,
        urls: List<String>,
        userAgent: String?,
        bufferedMs: Long,
        engine: String,
    ) {
        val targets = urls.distinct().take(MAX_PREFETCH_URLS)
        if (targets.isEmpty()) return
        if (!StabilityMissingPolicy.prefetchAllowed(
                isMetered(context), isLowMemory(context),
            )
        ) {
            LiveStabilityProbe.markVerified(context, 63, engine)
            return
        }
        val segmentCount = StabilityMissingPolicy.segmentPrefetchCount(
            bufferedMs, metered = false,
        )
        if (segmentCount <= 0) return

        for (technique in listOf(14, 15, 63, 147)) {
            LiveStabilityProbe.markActive(context, technique, engine)
        }
        markCdnActive(context, engine)

        val probeResults = mutableListOf<StabilityMissingPolicy.ProbeResult>()
        var anyTargetFetched = false
        var anySegmentPrefetched = false

        for ((index, url) in targets.withIndex()) {
            if (Thread.currentThread().isInterrupted) break
            val first = fetch(url, MANIFEST_CAP_BYTES, userAgent = userAgent) ?: continue
            probeResults += StabilityMissingPolicy.ProbeResult(
                index, first.httpCode, first.elapsedMs,
            )
            if (!first.usable) continue
            anyTargetFetched = true

            val playlist = first.body.toString(Charsets.UTF_8)
            val isHls = playlist.startsWith("#EXTM3U") ||
                first.contentType.contains("mpegurl", ignoreCase = true)
            if (!isHls) {
                // Direct stream: the bounded prefix fetch above is
                // the segment prefetch for this neighbour.
                anySegmentPrefetched = true
                continue
            }

            var mediaPlaylist = playlist
            var mediaBaseUrl = url
            val variantUri = StabilityMissingPolicy.hlsVariantUri(playlist)
            if (variantUri != null) {
                val variantUrl = resolve(url, variantUri) ?: continue
                val variant = fetch(variantUrl, MANIFEST_CAP_BYTES, userAgent = userAgent) ?: continue
                if (!variant.usable) continue
                mediaPlaylist = variant.body.toString(Charsets.UTF_8)
                mediaBaseUrl = variantUrl
            }
            for (segmentUri in StabilityMissingPolicy.hlsSegmentUris(
                mediaPlaylist, segmentCount,
            )) {
                if (Thread.currentThread().isInterrupted) break
                val segmentUrl = resolve(mediaBaseUrl, segmentUri) ?: continue
                val segment = fetch(
                    segmentUrl, SEGMENT_CAP_BYTES,
                    rangeBytes = SEGMENT_CAP_BYTES,
                    userAgent = userAgent,
                )
                if (segment != null && segment.usable) {
                    anySegmentPrefetched = true
                }
            }
        }

        if (StabilityMissingPolicy.fastestProbe(probeResults) != null) {
            markCdnVerified(context, engine)
        }
        if (anyTargetFetched) {
            LiveStabilityProbe.markVerified(context, 14, engine)
            LiveStabilityProbe.markVerified(context, 147, engine)
        }
        if (anySegmentPrefetched) {
            LiveStabilityProbe.markVerified(context, 15, engine)
        }
        LiveStabilityProbe.markVerified(context, 63, engine)
    }

    private fun resolve(baseUrl: String, uri: String): String? =
        baseUrl.toHttpUrlOrNull()?.resolve(uri)?.toString()

}
