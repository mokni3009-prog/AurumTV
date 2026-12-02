package com.aurumtv.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.aurumtv.app.data.DnsModule
import com.aurumtv.app.report.LiveStabilityProbe
import okhttp3.CacheControl
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * App-side network support for approved missing stability features.
 * Requests go only to the stream/alternate/key server already
 * supplied by the user's own playlist. Results leaving this object
 * are generic indexes/statuses/timings/feature IDs only — never a
 * URL, host, name or account value.
 *
 * HTTP 884 is a permanent provider refusal: no retry, ever.
 */
internal object StabilityNetworkSupport {

    private const val MAX_MANIFEST_BYTES = 512 * 1024
    private const val MAX_SEGMENT_PREFETCH_BYTES = 64 * 1024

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

    private fun client(context: Context, timeoutMs: Long) =
        DnsModule.playbackClient(context, DnsModule.selectedProvider(context))
            .newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * #64/#66/#77/#89 (once) + #90: no-cache probe of supplied
     * alternates and fastest usable edge. One request per supplied
     * URL, no retries; 884 is recorded as unusable.
     */
    fun probeAlternates(
        context: Context,
        urls: List<String>,
        engine: String,
    ): StabilityMissingPolicy.ProbeResult? {
        if (urls.isEmpty()) return null
        val http = client(context, 3_000L)
        val results = urls.mapIndexed { index, url ->
            val started = System.currentTimeMillis()
            val code = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("Range", "bytes=0-0")
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Cache-Control", "no-cache")
                    .header("Pragma", "no-cache")
                    .build()
                http.newCall(request).execute().use { it.code }
            }.getOrDefault(-1)
            StabilityMissingPolicy.ProbeResult(
                index, code, System.currentTimeMillis() - started,
            )
        }
        val fastest = StabilityMissingPolicy.fastestProbe(results)
        for (technique in listOf(64, 66, 77, 89, 90)) {
            if (fastest != null) {
                LiveStabilityProbe.markVerified(context, technique, engine)
            } else {
                LiveStabilityProbe.markFailed(
                    context, technique, engine, "cdn-probe-no-usable-edge",
                )
            }
        }
        return fastest
    }

    /**
     * #14/#15/#63/#147: adjacent/fast-zap manifest preload plus a
     * bounded 1..3 segment prefetch, unmetered only. Bodies are
     * discarded after generic feature detection; only the shared
     * HTTP cache may retain what the server allows it to retain.
     */
    fun prefetchAdjacent(
        context: Context,
        urls: List<String>,
        bufferedMs: Long,
        engine: String,
    ) {
        val metered = isMetered(context)
        LiveStabilityProbe.markActive(context, 63, engine)
        if (!StabilityMissingPolicy.prefetchAllowed(metered, lowMemory = false)) {
            return
        }
        val segmentBudget =
            StabilityMissingPolicy.segmentPrefetchCount(bufferedMs, metered)
        val http = client(context, 4_000L)
        for (url in urls.distinct().take(2)) {
            val manifest = fetchText(http, url, MAX_MANIFEST_BYTES) ?: continue
            LiveStabilityProbe.markVerified(context, 14, engine)
            LiveStabilityProbe.markVerified(context, 147, engine)
            val features = StabilityMissingPolicy.detectHlsFeatures(manifest)
            LiveStabilityProbe.onHlsFeatures(context, features, engine)
            if (segmentBudget <= 0) continue
            val segments = segmentUris(url, manifest).takeLast(segmentBudget)
            var fetched = 0
            for (segment in segments) {
                if (fetchBytes(http, segment, MAX_SEGMENT_PREFETCH_BYTES)) {
                    fetched++
                }
            }
            if (fetched > 0) {
                LiveStabilityProbe.markVerified(context, 15, engine)
            }
        }
    }

    /**
     * #214/#194/#195: key reachability from an already fetched
     * manifest shape. The key URI is resolved and requested only
     * from its own server; it is never stored or reported.
     */
    fun checkKeyReachability(
        context: Context,
        manifestUrl: String,
        manifest: String,
        engine: String,
    ): Boolean? {
        val keyUri = Regex("""#EXT-X-KEY:[^\n]*URI="([^"]+)"""")
            .find(manifest)?.groupValues?.get(1) ?: return null
        val resolved = resolve(manifestUrl, keyUri) ?: return false
        val http = client(context, 3_000L)
        val ok = fetchBytes(http, resolved, 1024)
        if (ok) {
            LiveStabilityProbe.markVerified(context, 214, engine)
            LiveStabilityProbe.markActive(context, 195, engine)
        } else {
            LiveStabilityProbe.markFailed(
                context, 214, engine, "key-unreachable",
            )
        }
        return ok
    }

    private fun segmentUris(manifestUrl: String, manifest: String): List<String> =
        manifest.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { resolve(manifestUrl, it) }
            .toList()

    private fun resolve(base: String, relative: String): String? =
        runCatching { URI(base).resolve(relative).toString() }.getOrNull()

    private fun fetchText(
        http: okhttp3.OkHttpClient,
        url: String,
        maxBytes: Int,
    ): String? = runCatching {
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { response ->
            if (response.code == 884 || !response.isSuccessful) return null
            val bytes = response.body?.byteStream()?.let { readLimited(it, maxBytes) }
                ?: return null
            bytes.toString(Charsets.UTF_8)
        }
    }.getOrNull()

    private fun readLimited(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun fetchBytes(
        http: okhttp3.OkHttpClient,
        url: String,
        maxBytes: Int,
    ): Boolean = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${maxBytes - 1}")
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 884) return false
            if (!response.isSuccessful && response.code != 206) return false
            response.body?.byteStream()?.let { readLimited(it, maxBytes) }
            true
        }
    }.getOrDefault(false)
}
