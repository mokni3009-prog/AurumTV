package com.aurumtv.app.data

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.net.InetAddress
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.aurumtv.app.report.ErrorReporter
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Playlist download + streaming import for AURUM TV — written fresh
 * from the `playlist-download` skill (download half), the
 * `local-database` skill §4 (streaming import half), the
 * `three-layer-recovery` skill (884 = permanent refusal, per-source
 * circuit breaker) and the `android-dns-doh` skill (rule 12-ج).
 *
 * Pipeline (playlist-download §2 — seven stages, in this order):
 *  1. FETCH    — ONE HTTP request, streamed in 64 KiB chunks to a temp
 *                file in cacheDir. The body is NEVER held in memory.
 *                (Chunk size raised from the skill's 8 KiB shape under
 *                the doc's max-speed rule; streaming invariants are
 *                unchanged and progress is throttled at the source.)
 *  2. SNIFF    — content decides the type, never the extension (§8.1).
 *  3. DISCOVER — count-only state machine teed into the download
 *                stream (link) or pass 1 over the file (local file):
 *                count, keep nothing. Overlapping discovery with the
 *                transfer removes one full parse from the critical
 *                path; the 884/status gate runs before any body byte.
 *  4. LOAD     — pass over the temp file: batches of 1000 into Room,
 *                one atomic transaction (channels/movies/series rows
 *                batched, episodes after their series rows — FK order).
 *  5. VERIFY   — exact per-kind/per-package/episode counts INSIDE the
 *                transaction, before commit; mismatch rolls back and
 *                the previous library is preserved.
 *  6. DONE     — counters set, `lastImportAt` set, import_state DONE.
 *  7. CLEANUP  — temp file deleted in `finally`, always.
 *
 * A local file gets a fresh stream per pass; a revoked SAF permission
 * between passes is a clean `Failed`, never empty lists.
 *
 * HTTP 884 — REJECTED (plan rule 12-أ, coach 2026-12-01; opposite of
 * Zeno TV which accepts 884 with a body):
 *  - 884 (and 885, same family) is a provider refusal, never a success,
 *    never parsed — with a body or without one.
 *  - Clear French error to the user, ZERO retries (a retry storm turns
 *    a temporary refusal into a longer ban), and it counts as a
 *    circuit-breaker failure for the source (three-layer-recovery §5:
 *    after [CIRCUIT_BREAKER_THRESHOLD] consecutive failures the source
 *    is marked unavailable until the user retries manually).
 *  - A failure response is NEVER cached as a playlist, and a failed
 *    refresh NEVER overwrites the last good rows.
 *
 * User-Agent = VLC on every HTTP request (rule 12-ب): the UA is set in
 * ONE place (the interceptor in [DnsModule.appClient]) so a new call
 * site cannot forget it. Never an empty UA, never the app's own UA.
 *
 * DNS (rule 12-ج, android-dns-doh): Google (8.8.8.8/8.8.4.4) default,
 * Cloudflare (1.1.1.1/1.0.0.1) option, via DNS-over-HTTPS with pinned
 * bootstrap hosts — MANDATORY, no silent fallback to system DNS.
 * Honest limit (documented, not hidden): the VLC engine resolves
 * via system DNS — the chosen DNS covers the ExoPlayer path and the
 * app's own HTTP client only.
 *
 * Privacy (ABSOLUTE): this file never logs a URL, a MAC or a
 * subscription detail. Error paths carry only the error TYPE and the
 * HTTP status code — never the URL, never the body.
 */
class SourceImport(
    private val context: Context,
    private val db: AppDatabase,
    private val client: OkHttpClient = DnsModule.appClient(context, DnsModule.selectedProvider(context)),
) {

    companion object {
        private const val TAG = "AurumImport"

        /** Streaming copy chunk — the body is never held in memory. */
        const val COPY_BUFFER_BYTES: Int = 64 * 1024

        /** BufferedReader size for the two parse passes. */
        const val READ_BUFFER_BYTES: Int = 64 * 1024

        /** Source-side progress throttle (watchdog still sees real progress). */
        const val PROGRESS_THROTTLE_MS: Long = 200L

        /** Import batch size (local-database §4.3). */
        const val IMPORT_BATCH_SIZE: Int = 1000

        /** Natural-key matching queries are batched ≤ 500 (§4.3). */
        const val MATCH_BATCH_SIZE: Int = 500

        /** Chunked deletes use `IN (:ids)` chunked ≤ 500 (§3.4). */
        const val DELETE_CHUNK_SIZE: Int = 500

        /** Per-source circuit breaker: consecutive failures before the source is marked unavailable. */
        const val CIRCUIT_BREAKER_THRESHOLD: Int = 5

        /** Stall watchdog: no progress for this long = failed import (playlist-download §9). */
        const val STALL_TIMEOUT_MS: Long = 60_000L
    }

    // ------------------------------------------------------------------
    // Public result
    // ------------------------------------------------------------------

    sealed class ImportResult {
        data class Done(
            val channels: Int,
            val films: Int,
            val series: Int,
            val packages: Int,
            val malformed: Int,
            val exactMatch: Boolean, // computed (loaded == discovered), never a literal true
        ) : ImportResult()

        data class Failed(val message: String) : ImportResult() // short French, ≤ 300 chars
    }

    enum class ImportStage { CONNECTING, DOWNLOADING, DISCOVERING, LOADING, FINALIZING, DONE }

    /**
     * Real pipeline progress (playlist-download §7.2/§9.2). Counts are
     * discovered counts during DISCOVERING and loaded counts during
     * LOADING/FINALIZING; totals are the discovered totals once known.
     * No synthetic percentage is invented here — the UI derives one only
     * when a real denominator exists.
     */
    data class ImportProgress(
        val stage: ImportStage,
        val bytesDownloaded: Long = 0L,
        val totalBytes: Long? = null,
        val channels: Int = 0,
        val films: Int = 0,
        val series: Int = 0,
        val totalChannels: Int? = null,
        val totalFilms: Int? = null,
        val totalSeries: Int? = null,
        val entriesProcessed: Int = 0,
        val totalEntries: Int? = null,
        val httpStatus: Int? = null,
        val redirectCount: Int = 0,
    )

    sealed class ImportError(message: String) : Exception(message) {
        /** HTTP 884 / 885 — provider refusal. Zero retries, counts as a circuit-breaker failure. */
        class ProviderRefusal884 : ImportError("Refus du fournisseur (884) — réessayez plus tard")
        class NotAPlaylist : ImportError("Ce lien n'est pas une liste de chaînes")
        class EmptyList : ImportError("La liste est vide")
        class HttpError(val code: Int) : ImportError("Erreur du serveur ($code)")
        class NetworkError : ImportError("Connexion impossible — vérifiez votre connexion")
        /** Generic transport kind only: dns/timeout/connect/tls/redirect/truncated/io. */
        class TransportError(val kind: String) :
            ImportError("Connexion impossible — vérifiez votre connexion")
        class TruncatedBody : ImportError("Téléchargement incomplet — veuillez réessayer")
        class FileError : ImportError("Fichier introuvable ou illisible")
        class DnsError : ImportError("Fournisseur DNS injoignable — essayez l'autre fournisseur")
        class Stalled(message: String) : ImportError(message)
        /** Exact verification failed before commit; transaction rolled back. */
        class IncompleteList : ImportError("Import incomplet — veuillez réessayer")
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    /**
     * Imports (or re-imports) [profileId]'s source into Room.
     * The profile must exist ([ProfileManager.requireProfileForImport]).
     * A disabled profile is re-enabled first (profile-lifecycle §7 /
     * local-database §4.5 — skill default; coach confirmation still open).
     *
     * On failure the profile's previous rows are left untouched — a
     * failed refresh never overwrites the last good library
     * (playlist-download §1.5; offline-first, local-first adaptation:
     * the DB stays the source of truth until the new fetch is verified).
     */
    suspend fun import(
        profileId: String,
        onProgress: (ImportProgress) -> Unit = {},
    ): ImportResult = withContext(Dispatchers.IO) {
        val profileDao = db.profileDao()
        ErrorReporter.setPhase("importing")
        val profile = profileDao.byId(profileId)
        if (profile == null) {
            ErrorReporter.reportTechnical(
                context, ErrorReporter.TYPE_IMPORT_ERROR,
                "import", "profile-missing",
                mapOf("stage" to "CONNECTING"),
            )
            return@withContext ImportResult.Failed("Profil introuvable: veuillez créer la liste à nouveau")
        }
        if (!profile.enabled) profileDao.setEnabled(profileId, true)

        db.importStateDao().put(
            ImportStateEntity(
                profileId = profileId,
                phase = ImportPhase.DISCOVERING,
                startedAt = System.currentTimeMillis(),
            ),
        )

        val lastProgressAt = AtomicLong(System.currentTimeMillis())
        val lastProgress = AtomicReference(
            ImportProgress(
                stage = if (profile.sourceType == SourceType.FILE) {
                    ImportStage.DISCOVERING
                } else {
                    ImportStage.CONNECTING
                },
            ),
        )
        val activeCall = AtomicReference<Call?>(null)
        val watchdogFired = AtomicBoolean(false)
        val progressSink: (ImportProgress) -> Unit = { progress ->
            lastProgress.set(progress)
            lastProgressAt.set(System.currentTimeMillis())
            onProgress(progress)
        }
        progressSink(lastProgress.get())

        try {
            val result = coroutineScope {
                val work = async {
                    when (profile.sourceType) {
                        SourceType.FILE -> importLocalFile(profile, progressSink)
                        SourceType.LINK_M3U, SourceType.LINK_M3U8 ->
                            importLink(profile, progressSink, activeCall, watchdogFired)
                    }
                }
                work.invokeOnCompletion { cause ->
                    if (cause is CancellationException) activeCall.get()?.cancel()
                }
                val watchdog = launch {
                    while (work.isActive) {
                        delay(1_000L)
                        if (work.isActive &&
                            System.currentTimeMillis() - lastProgressAt.get() >= STALL_TIMEOUT_MS
                        ) {
                            watchdogFired.set(true)
                            activeCall.get()?.cancel()
                            work.cancel()
                            break
                        }
                    }
                }
                try {
                    work.await()
                } finally {
                    watchdog.cancel()
                }
            }
            when (result) {
                is ImportResult.Done -> {
                    if (result.malformed > 0 || !result.exactMatch) {
                        ErrorReporter.reportTechnical(
                            context, ErrorReporter.TYPE_IMPORT_ERROR,
                            "import", "completed-with-anomalies",
                            mapOf(
                                "stage" to "DONE",
                                "sourceType" to profile.sourceType.name,
                                "channels" to result.channels.toString(),
                                "films" to result.films.toString(),
                                "series" to result.series.toString(),
                                "packages" to result.packages.toString(),
                                "malformed" to result.malformed.toString(),
                                "exactMatch" to result.exactMatch.toString(),
                            ),
                        )
                    }
                    progressSink(
                        ImportProgress(
                            stage = ImportStage.DONE,
                            channels = result.channels,
                            films = result.films,
                            series = result.series,
                            totalChannels = result.channels,
                            totalFilms = result.films,
                            totalSeries = result.series,
                            entriesProcessed = result.channels + result.films,
                            totalEntries = result.channels + result.films,
                        ),
                    )
                    db.importStateDao().put(
                        ImportStateEntity(
                            profileId = profileId,
                            phase = ImportPhase.DONE,
                            discoveredChannels = result.channels,
                            discoveredMovies = result.films,
                            discoveredSeries = result.series,
                            discoveredPackages = result.packages,
                            discoveredMalformed = result.malformed,
                            loadedChannels = result.channels,
                            loadedMovies = result.films,
                            loadedSeries = result.series,
                            loadedPackages = result.packages,
                            startedAt = System.currentTimeMillis(),
                            finishedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                is ImportResult.Failed -> {
                    reportImportFailure(
                        "VerificationFailed", lastProgress.get(),
                        sourceType = profile.sourceType.name,
                    )
                    recordFailure(profileId, result.message)
                }
            }
            result
        } catch (e: CancellationException) {
            if (!watchdogFired.get()) throw e
            val last = lastProgress.get()
            val message = stalledMessage(last)
            reportImportFailure("Stalled", last, sourceType = profile.sourceType.name)
            recordFailure(profileId, message)
            ImportResult.Failed(message)
        } catch (e: ImportError.Stalled) {
            reportImportFailure("Stalled", lastProgress.get(), sourceType = profile.sourceType.name, throwable = e)
            recordFailure(profileId, e.message ?: "Importation bloquée. Réessayez.")
            ImportResult.Failed(e.message ?: "Importation bloquée. Réessayez.")
        } catch (e: ImportError.ProviderRefusal884) {
            // 884 counts as a circuit-breaker failure for the source.
            profileDao.recordFailure(profileId, System.currentTimeMillis())
            reportImportFailure(
                "ProviderRefusal884", lastProgress.get(),
                httpStatus = 884, sourceType = profile.sourceType.name, throwable = e,
            )
            recordFailure(profileId, e.message ?: "Refus du fournisseur (884)")
            ImportResult.Failed(e.message ?: "Refus du fournisseur (884)")
        } catch (e: ImportError) {
            reportImportFailure(
                e.javaClass.simpleName, lastProgress.get(),
                httpStatus = (e as? ImportError.HttpError)?.code,
                sourceType = profile.sourceType.name, throwable = e,
            )
            recordFailure(profileId, e.message ?: "Échec de l'import")
            ImportResult.Failed(e.message ?: "Échec de l'import")
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Report only the error TYPE — never the URL, never the payload.
            reportImportFailure(
                t.javaClass.simpleName, lastProgress.get(),
                sourceType = profile.sourceType.name, throwable = t,
            )
            recordFailure(profileId, "Échec de l'import: veuillez réessayer")
            ImportResult.Failed("Échec de l'import: veuillez réessayer")
        }
    }

    /**
     * Every import failure is reported with stage + generic counts /
     * status only. No URL, host, profile name, title or group name.
     */
    private fun reportImportFailure(
        errorClass: String,
        progress: ImportProgress,
        httpStatus: Int? = null,
        sourceType: String,
        throwable: Throwable? = null,
    ) {
        val extra = linkedMapOf(
            "stage" to progress.stage.name,
            "sourceType" to sourceType,
            "errorClass" to errorClass,
            "bytesDownloaded" to progress.bytesDownloaded.toString(),
            "totalBytesKnown" to (progress.totalBytes != null).toString(),
            "channels" to progress.channels.toString(),
            "films" to progress.films.toString(),
            "series" to progress.series.toString(),
            "totalChannels" to (progress.totalChannels?.toString() ?: "unknown"),
            "totalFilms" to (progress.totalFilms?.toString() ?: "unknown"),
            "totalSeries" to (progress.totalSeries?.toString() ?: "unknown"),
            "entriesProcessed" to progress.entriesProcessed.toString(),
            "totalEntries" to (progress.totalEntries?.toString() ?: "unknown"),
        )
        val effectiveHttpStatus = httpStatus ?: progress.httpStatus
        if (effectiveHttpStatus != null) extra["httpStatus"] = effectiveHttpStatus.toString()
        extra["redirectCount"] = progress.redirectCount.toString()
        (throwable as? ImportError.TransportError)?.let { extra["transportKind"] = it.kind }
        if (throwable is ImportError.DnsError) extra["transportKind"] = "dns"
        if (throwable is ImportError.TruncatedBody) extra["transportKind"] = "truncated-body"
        if (throwable is ImportError.EmptyList) extra["transportKind"] = "empty-body"
        if (throwable is ImportError.NotAPlaylist) extra["transportKind"] = "not-a-playlist"
        if (throwable != null) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_IMPORT_ERROR,
                "import", "import-failed", throwable, extra,
            )
        } else {
            ErrorReporter.reportTechnical(
                context, ErrorReporter.TYPE_IMPORT_ERROR,
                "import", "import-failed", extra,
            )
        }
        // 884 is a provider refusal, already reported once as the
        // import failure; emitting network-failed too double-counted
        // one event in the field reports.
        if (errorClass != "ProviderRefusal884" &&
            (effectiveHttpStatus != null || errorClass in setOf(
                "Stalled", "NetworkError", "TransportError", "TruncatedBody",
                "DnsError", "HttpError",
                "SocketTimeoutException", "ConnectException",
                "UnknownHostException", "IOException",
            ))
        ) {
            ErrorReporter.reportTechnical(
                context, ErrorReporter.TYPE_NETWORK_ERROR,
                "import", "network-failed", extra,
            )
        }
    }

    private fun stalledMessage(last: ImportProgress): String {
        val stage = when (last.stage) {
            ImportStage.CONNECTING -> "connexion"
            ImportStage.DOWNLOADING -> "téléchargement"
            ImportStage.DISCOVERING -> "analyse"
            ImportStage.LOADING -> "importation"
            ImportStage.FINALIZING -> "finalisation"
            ImportStage.DONE -> "finalisation"
        }
        val counts = when {
            last.totalEntries != null -> "${last.entriesProcessed}/${last.totalEntries}"
            last.stage == ImportStage.DOWNLOADING && last.totalBytes != null ->
                "${last.bytesDownloaded}/${last.totalBytes} octets"
            last.stage == ImportStage.DOWNLOADING -> "${last.bytesDownloaded} octets"
            else -> "${last.channels + last.films + last.series}"
        }
        return "Importation bloquée — $stage $counts. Réessayez."
    }

    private suspend fun recordFailure(profileId: String, message: String) {
        runCatching {
            db.importStateDao().put(
                ImportStateEntity(
                    profileId = profileId,
                    phase = ImportPhase.FAILED,
                    startedAt = System.currentTimeMillis(),
                    finishedAt = System.currentTimeMillis(),
                    errorCode = message.take(300),
                ),
            )
        }
    }

    // ------------------------------------------------------------------
    // Link import — one HTTP request, streamed to a temp file
    // ------------------------------------------------------------------

    private suspend fun importLink(
        profile: ProfileEntity,
        onProgress: (ImportProgress) -> Unit,
        activeCall: AtomicReference<Call?>,
        watchdogFired: AtomicBoolean,
    ): ImportResult {
        val tempFile = File.createTempFile("aurum-import-", ".m3u", context.cacheDir)
        try {
            onProgress(ImportProgress(stage = ImportStage.CONNECTING))
            val connectStartedAt = SystemClock.elapsedRealtime()
            // ONE request only — no rapid retries (the server rate-limits).
            val request = Request.Builder().url(profile.sourceRef).get().build()
            val call = client.newCall(request)
            activeCall.set(call)
            val response = try {
                call.execute()
            } catch (e: java.io.IOException) {
                throw classifyTransport(e, watchdogFired)
            }
            var discovery: M3uParser.Discovery? = null
            response.use { resp ->
                var redirectCount = 0
                var prior = resp.priorResponse
                while (prior != null) {
                    redirectCount++
                    prior = prior.priorResponse
                }
                onProgress(
                    ImportProgress(
                        stage = ImportStage.DOWNLOADING,
                        httpStatus = resp.code,
                        redirectCount = redirectCount,
                    ),
                )
                // 884 / 885: provider refusal — never a success, never
                // parsed. The status gate runs BEFORE any body byte is
                // accepted for discovery or written to the temp file.
                if (resp.code == 884 || resp.code == 885) throw ImportError.ProviderRefusal884()
                if (resp.code !in 200..299) throw ImportError.HttpError(resp.code)
                val body = resp.body ?: throw ImportError.EmptyList()
                val totalBytes = body.contentLength().takeIf { it >= 0L }
                var downloaded = 0L
                // Discovery counting overlaps the download: the same
                // bytes written to the temp file are decoded and fed
                // line by line to the count-only state machine. This
                // removes the separate discovery re-read of the whole
                // file after a slow transfer, while keeping one
                // request, complete load and exact verification.
                val counter = M3uParser.DiscoveryCounter()
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                val charBuffer = CharBuffer.allocate(COPY_BUFFER_BYTES)
                val pendingLine = StringBuilder()
                fun feedDecoded(endOfInput: Boolean) {
                    while (true) {
                        charBuffer.flip()
                        while (charBuffer.hasRemaining()) {
                            val c = charBuffer.get()
                            if (c == '\n') {
                                counter.acceptLine(pendingLine.toString())
                                pendingLine.setLength(0)
                            } else {
                                pendingLine.append(c)
                            }
                        }
                        charBuffer.clear()
                        if (!endOfInput) return
                        // Final flush pass, then done.
                        if (decoder.flush(charBuffer).isUnderflow) {
                            charBuffer.flip()
                            while (charBuffer.hasRemaining()) pendingLine.append(charBuffer.get())
                            charBuffer.clear()
                            return
                        }
                    }
                }
                fun emitDownloading() {
                    val snap = counter.snapshot()
                    onProgress(
                        ImportProgress(
                            stage = ImportStage.DOWNLOADING,
                            bytesDownloaded = downloaded,
                            totalBytes = totalBytes,
                            channels = snap.channels,
                            films = snap.films,
                            series = snap.series,
                            entriesProcessed = snap.totalEntries,
                            httpStatus = resp.code,
                            redirectCount = redirectCount,
                        ),
                    )
                }
                emitDownloading()
                try {
                    // Stream 64 KiB chunks to the temp file — never hold
                    // the body in memory. Progress is emitted at most
                    // every 200 ms at the SOURCE: previously every 8 KiB
                    // chunk posted to the UI thread, which could queue
                    // tens of thousands of runOnUiThread calls. A chunk
                    // arriving after a quiet period still emits
                    // immediately, so the stall watchdog sees real
                    // progress and never fires on a moving download.
                    body.byteStream().use { input ->
                        BufferedOutputStream(
                            FileOutputStream(tempFile),
                            COPY_BUFFER_BYTES,
                        ).use { output ->
                            val buffer = ByteArray(COPY_BUFFER_BYTES)
                            var read: Int
                            var lastEmitAt = 0L
                            while (input.read(buffer).also { read = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                output.write(buffer, 0, read)
                                downloaded += read
                                val byteBuffer = ByteBuffer.wrap(buffer, 0, read)
                                while (true) {
                                    val result = decoder.decode(byteBuffer, charBuffer, false)
                                    feedDecoded(endOfInput = false)
                                    if (result.isUnderflow) break
                                }
                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= PROGRESS_THROTTLE_MS) {
                                    lastEmitAt = now
                                    emitDownloading()
                                }
                            }
                            val tail = ByteBuffer.allocate(0)
                            while (true) {
                                val result = decoder.decode(tail, charBuffer, true)
                                feedDecoded(endOfInput = false)
                                if (result.isUnderflow) break
                            }
                            feedDecoded(endOfInput = true)
                            if (pendingLine.isNotEmpty()) {
                                counter.acceptLine(pendingLine.toString())
                                pendingLine.setLength(0)
                            }
                            emitDownloading()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: java.io.IOException) {
                    throw classifyTransport(e, watchdogFired)
                }
                if (downloaded == 0L) throw ImportError.EmptyList()
                if (totalBytes != null && downloaded < totalBytes) {
                    throw ImportError.TruncatedBody()
                }
                discovery = counter.finish()
                // Privacy-safe phase timing: durations/counts/booleans
                // only — never URL, host, titles or group names.
                Log.i(
                    TAG,
                    "phase=download_discovery ms=" +
                        (SystemClock.elapsedRealtime() - connectStartedAt) +
                        " bytes=" + downloaded +
                        " contentLengthKnown=" + (totalBytes != null) +
                        " protocol=" + resp.protocol +
                        " channels=" + discovery!!.channels +
                        " films=" + discovery!!.films +
                        " series=" + discovery!!.series +
                        " packages=" + discovery!!.packages +
                        " malformed=" + discovery!!.malformed,
                )
                // Expiry: read from the subscriber's own server response
                // (plan decision 5) — never hardcoded.
                ExpiryParser.fromHeaders(resp.headers)?.let { expiresAt ->
                    db.profileDao().setExpiresAt(profile.id, expiresAt)
                }
            }
            activeCall.set(null)
            if (tempFile.length() == 0L) throw ImportError.EmptyList()
            return importTempFile(profile, tempFile, onProgress, discovery)
        } finally {
            activeCall.set(null)
            runCatching { tempFile.delete() } // temp file deleted in `finally`, always
        }
    }

    private suspend fun classifyTransport(
        e: java.io.IOException,
        watchdogFired: AtomicBoolean,
    ): Exception {
        if (watchdogFired.get()) {
            return ImportError.Stalled("Importation bloquée — téléchargement. Réessayez.")
        }
        if (!currentCoroutineContext().isActive) return CancellationException()
        return when (e) {
            is java.net.UnknownHostException -> ImportError.DnsError()
            is java.net.SocketTimeoutException -> ImportError.TransportError("timeout")
            is java.net.ConnectException -> ImportError.TransportError("connect")
            is javax.net.ssl.SSLException -> ImportError.TransportError("tls")
            is java.net.ProtocolException -> ImportError.TransportError("redirect-protocol")
            is java.io.EOFException -> ImportError.TransportError("truncated-body")
            else -> ImportError.TransportError("io")
        }
    }

    // ------------------------------------------------------------------
    // Local file import — a fresh stream per pass
    // ------------------------------------------------------------------

    private suspend fun importLocalFile(
        profile: ProfileEntity,
        onProgress: (ImportProgress) -> Unit,
    ): ImportResult {
        val uri = runCatching { Uri.parse(profile.sourceRef) }.getOrNull()
            ?: throw ImportError.FileError()
        // Pass 1 — discovery, fresh stream.
        val discovery = context.contentResolver.openInputStream(uri)
            ?.use { stream -> discoverWithProgress(readerOf(stream), onProgress) }
            ?: throw ImportError.FileError()
        if (discovery.mediaPlaylist) throw ImportError.NotAPlaylist()
        if (discovery.totalEntries == 0) throw ImportError.EmptyList()
        // Pass 2 — load, fresh stream (a revoked SAF permission between
        // passes is a clean Failed, never empty lists).
        val loaded = context.contentResolver.openInputStream(uri)
            ?.use { stream -> loadIntoRoom(profile, discovery, readerOf(stream), onProgress) }
            ?: throw ImportError.FileError()
        return finishImport(profile, discovery, loaded, onProgress)
    }

    // ------------------------------------------------------------------
    // Two-pass import over the temp file
    // ------------------------------------------------------------------

    private suspend fun importTempFile(
        profile: ProfileEntity,
        tempFile: File,
        onProgress: (ImportProgress) -> Unit,
        overlappedDiscovery: M3uParser.Discovery? = null,
    ): ImportResult {
        // Discovery already counted during the download (link path);
        // otherwise pass 1 over the temp file: count, keep nothing.
        val discovery = overlappedDiscovery ?: FileInputStream(tempFile).use { stream ->
            discoverWithProgress(readerOf(stream), onProgress)
        }
        // Sniffing gate (§8.1): a 2xx body that is not a playlist
        // (login page, error page, empty body) is a failure — the
        // status code is not the gate. A single HLS media playlist is
        // not a channel list.
        if (discovery.mediaPlaylist) throw ImportError.NotAPlaylist()
        if (discovery.totalEntries == 0) throw ImportError.EmptyList()
        // Pass 2 — load, in batches of 1000.
        val loaded = FileInputStream(tempFile).use { stream ->
            loadIntoRoom(profile, discovery, readerOf(stream), onProgress)
        }
        return finishImport(profile, discovery, loaded, onProgress)
    }

    private suspend fun discoverWithProgress(
        reader: BufferedReader,
        onProgress: (ImportProgress) -> Unit,
    ): M3uParser.Discovery {
        val scope = currentCoroutineContext()
        onProgress(ImportProgress(stage = ImportStage.DISCOVERING))
        return M3uParser.discover(
            reader = reader,
            onProgress = { scope.ensureActive() },
            onDiscovery = { discovery ->
                scope.ensureActive()
                onProgress(
                    ImportProgress(
                        stage = ImportStage.DISCOVERING,
                        channels = discovery.channels,
                        films = discovery.films,
                        series = discovery.series,
                        entriesProcessed = discovery.totalEntries,
                    ),
                )
            },
        )
    }

    private data class LoadedCounts(
        val channels: Int,
        val films: Int,
        val series: Int,
        val packages: Int,
        val episodes: Int,
    )

    /**
     * Pass 2: streams entries and writes batches of 1000 inside ONE
     * atomic transaction (local-database §4.4 — the transaction holds
     * nothing in memory; pages live on disk / in the journal).
     * Sub-pass 2a writes channels + movies + series rows, sub-pass 2b
     * writes episodes — series rows first, so no FK violation.
     * Cleanup touches ONLY the profile being refreshed (§4.3).
     */
    private suspend fun loadIntoRoom(
        profile: ProfileEntity,
        discovery: M3uParser.Discovery,
        reader: BufferedReader,
        onProgress: (ImportProgress) -> Unit,
    ): LoadedCounts {
        val catalog = db.catalogDao()
        val profileId = profile.id
        db.importStateDao().put(
            ImportStateEntity(
                profileId = profileId,
                phase = ImportPhase.LOADING,
                discoveredChannels = discovery.channels,
                discoveredMovies = discovery.films,
                discoveredSeries = discovery.series,
                discoveredPackages = discovery.packages,
                discoveredMalformed = discovery.malformed,
                startedAt = System.currentTimeMillis(),
            ),
        )

        var loadedChannels = 0
        var loadedFilms = 0
        var loadedEpisodeLines = 0
        // Packages keyed by the NORMALISED (kind, group) identity that
        // StableIds.packageId hashes — case/space variants of one group
        // are one package, exactly as discovery counts them. The cached
        // id means the package hash is computed once per package, not
        // once per entry. Display name = first-seen trimmed group.
        data class PackageInfo(
            val id: String,
            val kind: String,
            val name: String,
            val sortOrder: Long,
        )
        val packagesByKey = LinkedHashMap<String, PackageInfo>()
        // Distinct series: (base title, group) -> series id, so the
        // series hash is computed once per series, not per episode.
        val seriesIdByKey = HashMap<String, String>()
        // Duplicate occurrences per table: duplicate URLs / duplicate
        // S/E entries are kept as separate rows (complete load).
        val channelOccurrences = DuplicateOccurrences()
        val movieOccurrences = DuplicateOccurrences()
        val episodeOccurrences = DuplicateOccurrences()
        fun emitLoading() {
            onProgress(
                ImportProgress(
                    stage = ImportStage.LOADING,
                    channels = loadedChannels,
                    films = loadedFilms,
                    series = seriesIdByKey.size,
                    totalChannels = discovery.channels,
                    totalFilms = discovery.films,
                    totalSeries = discovery.series,
                    entriesProcessed = loadedChannels + loadedFilms + loadedEpisodeLines,
                    totalEntries = discovery.totalEntries,
                ),
            )
        }
        emitLoading()
        val loadStartedAt = SystemClock.elapsedRealtime()

        db.withTransaction {
            // Cleanup of the profile being refreshed ONLY, id-only page
            // scan then explicit delete by ids, chunked ≤ 500 (§3.4).
            deleteProfileContent(profileId, onProgress, discovery)

            val channelBatch = ArrayList<ChannelEntity>(IMPORT_BATCH_SIZE)
            val movieBatch = ArrayList<MovieEntity>(IMPORT_BATCH_SIZE)
            val seriesBatch = ArrayList<SeriesEntity>(IMPORT_BATCH_SIZE)
            val episodeBatch = ArrayList<EpisodeEntity>(IMPORT_BATCH_SIZE)
            var channelSort = 0L
            var movieSort = 0L
            var seriesSort = 0L

            // Last-package / last-series caches: provider lists are
            // normally grouped consecutively, so the common case avoids
            // key building, map lookups and hashing entirely.
            var lastPackageKind: M3uParser.ContentKind? = null
            var lastPackageGroup: String? = null
            var lastPackageId: String = ""
            var lastSeriesBase: String? = null
            var lastSeriesGroup: String? = null
            var lastSeriesId: String = ""

            suspend fun flushSeries() {
                if (seriesBatch.isNotEmpty()) {
                    catalog.upsertSeriesList(seriesBatch)
                    seriesBatch.clear()
                }
            }

            // Streaming: one entry in, one row out — nothing accumulated
            // beyond the current batches of 1000 (flat-memory guarantee).
            val loadScope = currentCoroutineContext()
            val stream = M3uParser.streamEntries(reader) { loadScope.ensureActive() }
            reader.use {
                for (entry in stream.sequence) {
                    val group = entry.group?.ifBlank { null } ?: M3uParser.DEFAULT_GROUP
                    val packageId = if (entry.kind == lastPackageKind && group == lastPackageGroup) {
                        lastPackageId
                    } else {
                        val key = "${entry.kind}\u0001${StableIds.normalizedGroupName(group)}"
                        val info = packagesByKey.getOrPut(key) {
                            PackageInfo(
                                id = StableIds.packageId(profileId, entry.kind.dbValue, group),
                                kind = entry.kind.dbValue,
                                name = group.trim(),
                                sortOrder = packagesByKey.size.toLong(),
                            )
                        }
                        lastPackageKind = entry.kind
                        lastPackageGroup = group
                        lastPackageId = info.id
                        info.id
                    }
                    when (entry.kind) {
                        M3uParser.ContentKind.CHANNEL -> {
                            val baseId = StableIds.channelId(profileId, entry.url)
                            val occurrence = channelOccurrences.next(baseId)
                            channelBatch += ChannelEntity(
                                id = if (occurrence == 0) baseId
                                else StableIds.channelId(profileId, entry.url, occurrence),
                                profileId = profileId,
                                packageId = packageId,
                                originalPackageId = packageId,
                                name = entry.title,
                                url = entry.url,
                                logoUrl = entry.logo,
                                tvgId = entry.tvgId,
                                sortOrder = channelSort++,
                            )
                            loadedChannels++
                            if (channelBatch.size >= IMPORT_BATCH_SIZE) {
                                catalog.insertChannels(channelBatch)
                                channelBatch.clear()
                            }
                        }
                        M3uParser.ContentKind.FILM -> {
                            val baseId = StableIds.movieId(profileId, entry.url)
                            val occurrence = movieOccurrences.next(baseId)
                            movieBatch += MovieEntity(
                                id = if (occurrence == 0) baseId
                                else StableIds.movieId(profileId, entry.url, occurrence),
                                profileId = profileId,
                                packageId = packageId,
                                originalPackageId = packageId,
                                name = entry.title,
                                url = entry.url,
                                logoUrl = entry.logo,
                                posterUrl = entry.logo,
                                sortOrder = movieSort++,
                            )
                            loadedFilms++
                            if (movieBatch.size >= IMPORT_BATCH_SIZE) {
                                catalog.insertMovies(movieBatch)
                                movieBatch.clear()
                            }
                        }
                        M3uParser.ContentKind.SERIES -> {
                            val base = entry.seriesTitle ?: entry.title
                            val seriesId = if (base == lastSeriesBase && group == lastSeriesGroup) {
                                lastSeriesId
                            } else {
                                val key = StableIds.seriesKey(base, group)
                                val existing = seriesIdByKey[key]
                                val resolved = if (existing != null) {
                                    existing
                                } else {
                                    val newId = StableIds.seriesId(profileId, base, group)
                                    seriesIdByKey[key] = newId
                                    // Series rows are batched like every
                                    // other table (previously one Room
                                    // upsert per distinct series). The
                                    // batch is flushed before any episode
                                    // batch, so the episodes -> series FK
                                    // can never be violated.
                                    seriesBatch += SeriesEntity(
                                        id = newId,
                                        profileId = profileId,
                                        packageId = packageId,
                                        originalPackageId = packageId,
                                        title = base,
                                        posterUrl = entry.logo,
                                        sortOrder = seriesSort++,
                                    )
                                    if (seriesBatch.size >= IMPORT_BATCH_SIZE) flushSeries()
                                    newId
                                }
                                lastSeriesBase = base
                                lastSeriesGroup = group
                                lastSeriesId = resolved
                                resolved
                            }
                            loadedEpisodeLines++
                            val baseEpisodeId =
                                StableIds.episodeId(seriesId, entry.season, entry.episode)
                            val occurrence = episodeOccurrences.next(baseEpisodeId)
                            episodeBatch += EpisodeEntity(
                                id = if (occurrence == 0) baseEpisodeId
                                else StableIds.episodeId(
                                    seriesId, entry.season, entry.episode, occurrence,
                                ),
                                seriesId = seriesId,
                                season = entry.season,
                                episode = entry.episode,
                                title = entry.title,
                                url = entry.url,
                            )
                            if (episodeBatch.size >= IMPORT_BATCH_SIZE) {
                                flushSeries()
                                catalog.insertEpisodes(episodeBatch)
                                episodeBatch.clear()
                            }
                        }
                    }
                    val processed = loadedChannels + loadedFilms + loadedEpisodeLines
                    if (processed % IMPORT_BATCH_SIZE == 0) {
                        loadScope.ensureActive()
                        emitLoading()
                    }
                }
            }
            loadScope.ensureActive()
            if (channelBatch.isNotEmpty()) catalog.insertChannels(channelBatch)
            if (movieBatch.isNotEmpty()) catalog.insertMovies(movieBatch)
            flushSeries()
            if (episodeBatch.isNotEmpty()) catalog.insertEpisodes(episodeBatch)
            // Packages: one row per distinct normalised (kind, group),
            // in first-seen order, chunked like every other batch.
            val packageRows = packagesByKey.values.map { info ->
                PackageEntity(
                    id = info.id,
                    profileId = profileId,
                    kind = info.kind,
                    name = info.name,
                    sortOrder = info.sortOrder,
                )
            }
            packageRows.chunked(IMPORT_BATCH_SIZE).forEach { chunk ->
                catalog.insertPackages(chunk)
            }
            emitLoading()
            // Exact verification BEFORE commit, inside the same
            // transaction: per kind, per package and episodes. A
            // mismatch throws, the transaction rolls back, and the
            // previous library is preserved instead of being replaced
            // by an unverified one. Totals alone could hide a
            // kind/package transfer, so package row counts are
            // compared package by package.
            val verifyStartedAt = SystemClock.elapsedRealtime()
            val dbChannels = catalog.countChannelsByProfile(profileId)
            val dbMovies = catalog.countMoviesByProfile(profileId)
            val dbSeries = catalog.countSeriesByProfile(profileId)
            val dbEpisodes = catalog.countEpisodesByProfile(profileId)
            val dbPackages = catalog.countPackagesByProfile(profileId)
            val dbPackagesByKind = M3uParser.ContentKind.entries.associate { kind ->
                kind.dbValue to catalog.countPackagesByProfileAndKind(profileId, kind.dbValue)
            }.filterValues { it > 0 }
            val expectedByPackageId = packagesByKey.entries.associate { (key, info) ->
                info.id to (discovery.packageEntryCounts[key] ?: -1)
            }
            val actualByPackageId = HashMap<String, Int>()
            catalog.channelCountsByPackage(profileId).forEach {
                actualByPackageId[it.packageId] = it.rowCount
            }
            catalog.movieCountsByPackage(profileId).forEach {
                actualByPackageId[it.packageId] = it.rowCount
            }
            catalog.seriesCountsByPackage(profileId).forEach {
                actualByPackageId[it.packageId] = it.rowCount
            }
            val exact = loadedChannels == discovery.channels &&
                loadedFilms == discovery.films &&
                seriesIdByKey.size == discovery.series &&
                loadedEpisodeLines == discovery.episodes &&
                packagesByKey.size == discovery.packages &&
                dbChannels == discovery.channels &&
                dbMovies == discovery.films &&
                dbSeries == discovery.series &&
                dbEpisodes == discovery.episodes &&
                dbPackages == discovery.packages &&
                dbPackagesByKind == discovery.packagesByKind &&
                actualByPackageId == expectedByPackageId
            Log.i(
                TAG,
                "phase=verify_before_commit ms=" +
                    (SystemClock.elapsedRealtime() - verifyStartedAt) +
                    " exact=" + exact +
                    " channels=" + dbChannels +
                    " films=" + dbMovies +
                    " series=" + dbSeries +
                    " episodes=" + dbEpisodes +
                    " packages=" + dbPackages,
            )
            if (!exact) throw ImportError.IncompleteList()
        }
        Log.i(
            TAG,
            "phase=load ms=" + (SystemClock.elapsedRealtime() - loadStartedAt) +
                " channels=" + loadedChannels +
                " films=" + loadedFilms +
                " series=" + seriesIdByKey.size +
                " episodes=" + loadedEpisodeLines +
                " packages=" + packagesByKey.size,
        )
        return LoadedCounts(
            channels = loadedChannels,
            films = loadedFilms,
            series = seriesIdByKey.size,
            packages = packagesByKey.size,
            episodes = loadedEpisodeLines,
        )
    }

    /**
     * Deletes the profile's previous content (refresh only), children
     * first, id-only page scan + explicit delete by ids chunked ≤ 500
     * (local-database §3.4, §5.3; data-layer-footguns:
     * cascading-delete-ordering). Management rows (favorites, hidden,
     * user_order, history) are NOT deleted — they survive re-import,
     * keyed by stable ids (profile-lifecycle §7).
     */
    private suspend fun deleteProfileContent(
        profileId: String,
        onProgress: (ImportProgress) -> Unit,
        discovery: M3uParser.Discovery,
    ) {
        var lastEmitAt = 0L
        fun emitCleanup(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastEmitAt < PROGRESS_THROTTLE_MS) return
            lastEmitAt = now
            onProgress(
                ImportProgress(
                    stage = ImportStage.LOADING,
                    totalChannels = discovery.channels,
                    totalFilms = discovery.films,
                    totalSeries = discovery.series,
                    totalEntries = discovery.totalEntries,
                ),
            )
        }
        emitCleanup(force = true)
        val catalog = db.catalogDao()
        // Episodes first (children of series), then series, movies, channels, packages.
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            emitCleanup()
            val seriesIds = catalog.seriesIdsByProfile(profileId, DELETE_CHUNK_SIZE, offset)
            if (seriesIds.isEmpty()) break
            while (true) {
                currentCoroutineContext().ensureActive()
                emitCleanup()
                // Always page from offset 0 while deleting: advancing
                // the offset over a shrinking table skips rows.
                val epIds = catalog.episodeIdsBySeries(seriesIds, DELETE_CHUNK_SIZE, 0)
                if (epIds.isEmpty()) break
                catalog.deleteEpisodesByIds(epIds)
            }
            offset += seriesIds.size
        }
        chunkedDeleteByIds(
            fetch = { limit, off -> catalog.seriesIdsByProfile(profileId, limit, off) },
            delete = { ids -> catalog.deleteSeriesByIds(ids) },
        )
        chunkedDeleteByIds(
            fetch = { limit, off -> catalog.movieIdsByProfile(profileId, limit, off) },
            delete = { ids -> catalog.deleteMoviesByIds(ids) },
        )
        chunkedDeleteByIds(
            fetch = { limit, off -> catalog.channelIdsByProfile(profileId, limit, off) },
            delete = { ids -> catalog.deleteChannelsByIds(ids) },
        )
        chunkedDeleteByIds(
            fetch = { limit, off -> catalog.packageIdsByProfile(profileId, limit, off) },
            delete = { ids -> catalog.deletePackagesByIds(ids) },
        )
    }

    private suspend fun chunkedDeleteByIds(
        fetch: suspend (Int, Int) -> List<String>,
        delete: suspend (List<String>) -> Unit,
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            // Always fetch the first page: the previous rows were just
            // deleted, so advancing an offset over the shrinking table
            // skipped roughly half the old library, leaving stale rows
            // that then broke exact-count verification on re-import.
            val ids = fetch(DELETE_CHUNK_SIZE, 0)
            if (ids.isEmpty()) return
            delete(ids)
        }
    }

    /**
     * Post-commit sanity + activation. Exact verification already ran
     * INSIDE the load transaction before commit (mismatch = rollback,
     * old library preserved); here the counters are re-read and at
     * least one row of each present type is read back through the same
     * paging queries the UI reads from — never advance to Live TV with
     * empty lists. `exactMatch` is COMPUTED, never a literal true.
     */
    private suspend fun finishImport(
        profile: ProfileEntity,
        discovery: M3uParser.Discovery,
        loaded: LoadedCounts,
        onProgress: (ImportProgress) -> Unit,
    ): ImportResult {
        fun emitFinalizing() {
            onProgress(
                ImportProgress(
                    stage = ImportStage.FINALIZING,
                    channels = loaded.channels,
                    films = loaded.films,
                    series = loaded.series,
                    totalChannels = discovery.channels,
                    totalFilms = discovery.films,
                    totalSeries = discovery.series,
                    entriesProcessed = discovery.totalEntries,
                    totalEntries = discovery.totalEntries,
                ),
            )
        }
        emitFinalizing()
        val catalog = db.catalogDao()
        val profileDao = db.profileDao()
        val realChannels = catalog.countChannelsByProfile(profile.id)
        val realMovies = catalog.countMoviesByProfile(profile.id)
        val realSeries = catalog.countSeriesByProfile(profile.id)
        // All package rows of the profile (canonical kinds are
        // CHANNEL / FILM / SERIES — ContentKind names; the previous
        // count queried "MOVIE", which never matches the FILM rows the
        // import writes, so any list with a movie package failed
        // verification as «Import incomplet»).
        val realPackages = catalog.countPackagesByProfile(profile.id)
        val discoveredEpisodes = discovery.episodes
        val exactMatch = realChannels == discovery.channels &&
            realMovies == discovery.films &&
            realSeries == discovery.series &&
            realPackages == discovery.packages &&
            loaded.channels == discovery.channels &&
            loaded.films == discovery.films &&
            loaded.series == discovery.series &&
            loaded.packages == discovery.packages &&
            loaded.episodes == discoveredEpisodes
        if (!exactMatch) {
            return ImportResult.Failed("Import incomplet — veuillez réessayer")
        }
        // Read back through the UI paging queries (§4.6 step 3).
        if (discovery.channels > 0) {
            val page = catalog.channelsByProfilesPaged(listOf(profile.id), 1, 0)
            if (page.isEmpty()) return ImportResult.Failed("Import incomplet — veuillez réessayer")
        }
        if (discovery.films > 0) {
            val page = catalog.moviesByProfilesPaged(listOf(profile.id), 1, 0)
            if (page.isEmpty()) return ImportResult.Failed("Import incomplet — veuillez réessayer")
        }
        if (discovery.series > 0) {
            val page = catalog.seriesByProfilesPaged(listOf(profile.id), 1, 0)
            if (page.isEmpty()) return ImportResult.Failed("Import incomplet — veuillez réessayer")
        }
        profileDao.setCounts(
            id = profile.id,
            channels = realChannels,
            movies = realMovies,
            series = realSeries,
            packages = realPackages,
            lastImportAt = System.currentTimeMillis(),
        )
        emitFinalizing()
        // Rebuild the isFavorite mirrors from the favorites table (§2.4).
        rebuildFavoriteMirrors(profile.id)
        // No ANALYZE on the import path: it scans every index of a
        // just-loaded library and can take minutes on a low-end phone
        // while the user waits at 100%. The paging queries are served
        // by their composite indexes without planner statistics.
        return ImportResult.Done(
            channels = realChannels,
            films = realMovies,
            series = realSeries,
            packages = realPackages,
            malformed = discovery.malformed,
            exactMatch = exactMatch,
        )
    }

    /** Rebuilds the `isFavorite` mirrors from the `favorites` table after import (§2.4). */
    private suspend fun rebuildFavoriteMirrors(profileId: String) {
        // Canonical kind is FILM (ContentKind.name, as written by
        // ContentStore.toggleFavorite); "MOVIE" is read as a legacy
        // alias so any older row still restores its mirror.
        val favorites = db.favoriteDao().favoritesByProfileAndKind(profileId, M3uParser.ContentKind.CHANNEL.dbValue) +
            db.favoriteDao().favoritesByProfileAndKind(profileId, M3uParser.ContentKind.FILM.dbValue) +
            db.favoriteDao().favoritesByProfileAndKind(profileId, M3uParser.ContentKind.LEGACY_FILM_ALIAS) +
            db.favoriteDao().favoritesByProfileAndKind(profileId, M3uParser.ContentKind.SERIES.dbValue)
        val catalog = db.catalogDao()
        favorites.groupBy { it.kind }.forEach { (kind, rows) ->
            val ids = rows.map { it.contentKey }.distinct()
            ids.chunked(DELETE_CHUNK_SIZE).forEach { chunk ->
                when (kind) {
                    M3uParser.ContentKind.CHANNEL.dbValue -> catalog.setChannelFavorites(chunk)
                    M3uParser.ContentKind.FILM.dbValue, M3uParser.ContentKind.LEGACY_FILM_ALIAS -> catalog.setMovieFavorites(chunk)
                    M3uParser.ContentKind.SERIES.dbValue -> catalog.setSeriesFavorites(chunk)
                }
            }
        }
    }

    private fun readerOf(stream: java.io.InputStream): BufferedReader =
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8), READ_BUFFER_BYTES)
}

/**
 * DNS provider choice (rule 12-ج, android-dns-doh §5). Google is the
 * default; Cloudflare is the option. Do not add providers without a
 * coach decision.
 */
enum class DnsProvider { GOOGLE, CLOUDFLARE }

/**
 * App-level DNS + HTTP client (android-dns-doh §2–§4, playlist-download §4).
 *
 * - DoH via OkHttp `DnsOverHttps`, bootstrap hosts PINNED (mandatory —
 *   a build without them must not compile: the parameter is non-nullable
 *   with no default, pitfall P-02).
 * - The bootstrap client is built PLAIN (no custom `dns`) — handing a
 *   DoH-using client to the builder would recurse forever (P-01).
 * - The app client SHARES the bootstrap client's connection pool and
 *   dispatcher (built from it with `newBuilder()`).
 * - NO silent fallback to system DNS, ever. If the chosen provider is
 *   unreachable, the error surfaces as [SourceImport.ImportError.DnsError]
 *   with a provider-switch action — never a quiet system-DNS leak (P-05).
 * - Honest limit: VLC resolves via system DNS (P-09). This module
 *   covers the ExoPlayer path and the app's own HTTP client only.
 */
object DnsModule {

    /** Provider chosen in Settings (#23 dns); default Google. */
    fun selectedProvider(context: Context): DnsProvider {
        val value = context.applicationContext
            .getSharedPreferences("aurum_settings", Context.MODE_PRIVATE)
            .getString("dns", "google")
        return if (value == "cloudflare") DnsProvider.CLOUDFLARE else DnsProvider.GOOGLE
    }

    private const val GOOGLE_DOH_URL = "https://dns.google/dns-query"
    private const val CLOUDFLARE_DOH_URL = "https://cloudflare-dns.com/dns-query"

    /**
     * User-Agent = VLC on every HTTP request (rule 12-ب).
     * Derived from the bundled libVLC version — update the version
     * numbers here when the bundled libVLC is upgraded; never send an
     * empty UA, never the app's own UA (playlist-download §4.2).
     */
    const val VLC_USER_AGENT: String = com.aurumtv.app.VlcUserAgent.value

    // Maximum-speed rule: raised dispatcher/pool ceilings, automatic.
    // Server responses (429/884) still stop/back off; this never hammers refusals.
    const val MAX_REQUESTS: Int = 128
    const val MAX_REQUESTS_PER_HOST: Int = 32
    const val CONNECTION_POOL_SIZE: Int = 32

    fun maximumSpeedDispatcher(): okhttp3.Dispatcher =
        okhttp3.Dispatcher().apply {
            maxRequests = MAX_REQUESTS
            maxRequestsPerHost = MAX_REQUESTS_PER_HOST
        }

    /** Plain bootstrap client — NO custom dns (P-01). */
    fun bootstrapClient(context: Context): OkHttpClient =
        OkHttpClient.Builder()
            .dispatcher(maximumSpeedDispatcher())
            .connectionPool(okhttp3.ConnectionPool(CONNECTION_POOL_SIZE, 5, TimeUnit.MINUTES))
            .cache(okhttp3.Cache(File(context.cacheDir, "doh"), 10L * 1024 * 1024))
            .build()

    /** DoH resolver for [provider]. Bootstrap hosts are mandatory (P-02). */
    fun buildDoh(context: Context, provider: DnsProvider): DnsOverHttps {
        val bootstrapHosts: List<InetAddress> = when (provider) {
            DnsProvider.GOOGLE -> listOf(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4"),
            )
            DnsProvider.CLOUDFLARE -> listOf(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1"),
                InetAddress.getByName("162.159.36.1"),
                InetAddress.getByName("162.159.46.1"),
            )
        }
        val url = when (provider) {
            DnsProvider.GOOGLE -> GOOGLE_DOH_URL
            DnsProvider.CLOUDFLARE -> CLOUDFLARE_DOH_URL
        }.toHttpUrl()
        require(url.scheme == "https") { "DoH endpoint must be https" } // P-03
        return DnsOverHttps.Builder()
            .client(bootstrapClient(context))
            .url(url)
            .bootstrapDnsHosts(bootstrapHosts)
            .includeIPv6(true)
            .resolvePrivateAddresses(false) // public streams only (P-08)
            .resolvePublicAddresses(true)
            .build()
    }

    /** The app HTTP client: chosen DNS + VLC User-Agent on every request. */
    fun appClient(context: Context, provider: DnsProvider): OkHttpClient {
        val bootstrap = bootstrapClient(context)
        return bootstrap.newBuilder()
            // playlist-download §4.1 contract values: generous read
            // timeout (a 150k list streams for minutes), redirects on.
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .dns(buildDoh(context, provider))
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", VLC_USER_AGENT)
                        .header("Accept", "*/*")
                        .build(),
                )
            }
            // Transport-level retry only (route failure, stale pooled
            // connection) — it does NOT retry HTTP error statuses
            // (playlist-download §4.4). Status-based retry is owned by
            // SourceImport, and for 884 it is zero, always.
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Playback client (techniques 57/81/82/155/156/170/171): 10 s
     * connect, 30 s read, HTTP/2 + HTTP/1.1, shared keep-alive pool.
     * Import keeps its longer read timeout for huge playlists.
     */
    fun playbackClient(context: Context, provider: DnsProvider): OkHttpClient =
        appClient(context, provider).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(CONNECTION_POOL_SIZE, 5, TimeUnit.MINUTES))
            .build()

    /** Unit-test assertion for P-01: the bootstrap client must use system DNS. */
    fun assertBootstrapIsPlain(client: OkHttpClient) {
        check(client.dns == Dns.SYSTEM) { "Bootstrap client must not use custom DNS (P-01)" }
    }
}

/**
 * Expiry date from the subscriber's own server response (plan decision 5).
 * NEVER hardcoded — null until the server says otherwise.
 *
 * Sources, in order:
 *  1. Response headers `X-Subscription-Expires` / `X-Expires` /
 *     `Expires` — ISO-8601, RFC 1123 HTTP date, `yyyy-MM-dd`, or epoch
 *     seconds / millis.
 *  2. (Hook) a JSON metadata body, if the provider returns one — not
 *     implemented: providers differ, and inventing a field name would
 *     be guessing. Recorded as an open item in DEPS.md.
 *
 * The exact header name varies per provider; if the provider uses a
 * different name, add it here — do not hardcode a date anywhere.
 */
object ExpiryParser {
    private val HEADER_NAMES = listOf("X-Subscription-Expires", "X-Expires", "Expires")

    private val DATE_FORMATS = listOf(
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US), // RFC 1123
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US),
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US),
        SimpleDateFormat("yyyy-MM-dd", Locale.US),
    ).onEach { it.timeZone = TimeZone.getTimeZone("UTC") }

    fun fromHeaders(headers: okhttp3.Headers): Long? {
        for (name in HEADER_NAMES) {
            val raw = headers[name] ?: continue
            parseValue(raw.trim())?.let { return it }
        }
        return null
    }

    fun parseValue(raw: String): Long? {
        if (raw.isEmpty()) return null
        // Epoch seconds or millis.
        raw.toLongOrNull()?.let { epoch ->
            return when {
                epoch > 1_000_000_000_000L -> epoch // millis
                epoch > 1_000_000_000L -> epoch * 1000L // seconds
                else -> null
            }
        }
        for (format in DATE_FORMATS) {
            try {
                return format.parse(raw)?.time
            } catch (e: ParseException) {
                // Try the next format.
            }
        }
        return null
    }
}
