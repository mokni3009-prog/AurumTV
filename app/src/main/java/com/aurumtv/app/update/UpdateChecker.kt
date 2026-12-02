package com.aurumtv.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UpdateChecker — in-app self-update from GitHub Releases (from v1.0.0).
 *
 * Authority: `github-self-update` (§1–§5). The app checks GitHub
 * Releases, downloads the new APK itself, and installs it itself — with
 * the same signing key, so there is no uninstall and no manual download.
 * The user is asked once; the rest is automatic.
 *
 * Flow: check the latest release → compare versions (semver, strip the
 * leading `v`, never downgrade) → pick the asset (`*-universal.apk`
 * first, else the exact ABI split, else the first `.apk`) → download
 * with progress + cancellation (streamed to disk, 8 KB buffer, progress
 * posted only on percent change) → verify the size against
 * Content-Length → verify the published `.sha256` file BEFORE install
 * (coach decision 2026-12-01; the digest catches a corrupted transfer
 * before the installer is bothered — it is NOT a substitute for the
 * signature, which Android verifies on install) → install via a
 * PackageInstaller session (same release key, no uninstall).
 *
 * SHA-256 is STRICT: if the release publishes no `.sha256` asset for
 * the chosen APK, the update is refused (logged + reported) — the
 * release process must publish the digest next to every APK. A
 * mismatched digest deletes the file and reports, and never installs.
 *
 * Rules: unauthenticated GitHub API (60 req/hour/IP) — check once per
 * launch and on manual demand, never on a timer. A 403 is rate limiting,
 * not a bug: log locally, no error report, no user-visible error (auto).
 * Always disconnect() in finally, always close the stream with use {}.
 * Timeouts 10 s / 10 s for the check, 15 s / 30 s for the download.
 * The check flow must never crash the app; an automatic failure shows
 * nothing (silent degradation), a manual failure shows one toast.
 *
 * One update at a time ([updateInProgress] guard). Cancellation deletes
 * the partial file and stays silent (no error report, no toast).
 */
object UpdateChecker {

    private const val TAG = "AurumUpdate"
    private const val OWNER = "mokni3009-prog"
    private const val REPO = "AurumTV"
    private const val LATEST_URL = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val APK_FILE_NAME = "aurum-tv-update.apk"

    @Volatile var downloadCancelled = false
        private set

    private val updateInProgress = AtomicBoolean(false)
    private val checkedThisLaunch = AtomicBoolean(false)

    data class ReleaseInfo(
        val tag: String,
        val version: String,
        val apkUrl: String,
        val apkName: String,
        val sha256Url: String?,
        val changelog: String?
    )

    /** Auto-check once per launch (called 1.5 s after start by AppBootstrap). */
    fun checkOnLaunch(context: Context) {
        if (!checkedThisLaunch.compareAndSet(false, true)) return
        checkInBackground(context, manual = false, onAvailable = null)
    }

    /** Manual check from Settings / About. */
    fun checkNow(context: Context, manual: Boolean = true, onAvailable: ((ReleaseInfo) -> Unit)? = null) {
        checkInBackground(context, manual, onAvailable)
    }

    private fun checkInBackground(
        context: Context,
        manual: Boolean,
        onAvailable: ((ReleaseInfo) -> Unit)?
    ) {
        if (!updateInProgress.compareAndSet(false, true)) return // one update at a time
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                val latest = fetchLatest(context)
                val current = currentVersion(context)
                if (latest != null && isNewer(latest.version, current)) {
                    withContext(Dispatchers.Main) { onAvailable?.invoke(latest) }
                } else if (manual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, R.string.update_none, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (throwable: Throwable) {
                ErrorReporter.reportThrowable(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "check", throwable,
                    mapOf("manual" to manual.toString()),
                )
                // The check flow must never crash the app. Manual failure:
                // one toast. Automatic failure: silence.
                if (manual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, R.string.update_error, Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                updateInProgress.set(false)
            }
        }
    }

    /** One call, honest failures, no spam. */
    suspend fun fetchLatest(context: Context): ReleaseInfo? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(LATEST_URL)
            conn = url.openConnection() as HttpURLConnection
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            // GitHub's API requires a User-Agent; identify the app plainly.
            conn.setRequestProperty("User-Agent", "AURUM-TV")
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            if (conn.responseCode != 200) {
                if (isRateLimited(conn.responseCode)) {
                    // 403/429 from the unauthenticated GitHub API is rate
                    // limiting (60 req/hour/IP), not an app bug: local log
                    // only, no error report, no user-visible error
                    // (github-self-update §1 rule 3).
                    Log.w(TAG, "releases API rate-limited: HTTP ${conn.responseCode}")
                } else {
                    ErrorReporter.reportTechnical(
                        context, ErrorReporter.TYPE_UPDATE_ERROR,
                        "update", "fetch-latest-http",
                        mapOf("httpStatus" to conn.responseCode.toString()),
                    )
                }
                return@withContext null
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name", "")
            if (tag.isBlank()) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "missing-release-tag",
                )
                return@withContext null
            }
            val assets = json.optJSONArray("assets")
            if (assets == null) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "missing-release-assets",
                )
                return@withContext null
            }
            var apkUrl: String? = null
            var apkName: String? = null
            var sha256Url: String? = null
            // Asset selection: *-universal.apk first, else exact ABI split,
            // else the first .apk asset.
            val apkAssets = mutableListOf<Pair<String, String>>()
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val downloadUrl = asset.optString("browser_download_url", "")
                if (name.endsWith(".apk")) apkAssets.add(name to downloadUrl)
                if (name.endsWith(".sha256")) sha256Url = downloadUrl
            }
            if (apkAssets.isEmpty()) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "missing-apk-asset",
                    mapOf("assetCount" to assets.length().toString()),
                )
                return@withContext null
            }
            val universal = apkAssets.firstOrNull { it.first.endsWith("-universal.apk") }
            val abiMatch = apkAssets.firstOrNull { (name, _) ->
                Build.SUPPORTED_ABIS.any { abi ->
                    name.endsWith("-$abi.apk") || name.endsWith("-$abi-release.apk")
                }
            }
            val picked = universal ?: abiMatch ?: apkAssets.first()
            apkUrl = picked.second
            apkName = picked.first
            // The .sha256 file must belong to the picked APK when present.
            if (sha256Url != null && apkName != null) {
                val expectedShaName = "$apkName.sha256"
                var found: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name", "") == expectedShaName) {
                        found = asset.optString("browser_download_url", "")
                    }
                }
                sha256Url = found // null when the release forgot the digest
            }
            ReleaseInfo(tag, tag.trimStart('v', 'V'), apkUrl!!, apkName!!, sha256Url, json.optString("body", null))
        } catch (e: Exception) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_UPDATE_ERROR,
                "update", "fetch-latest", e,
            )
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) { }
        }
    }

    /**
     * True when GitHub refused the unauthenticated request for rate
     * limiting (403 primary limit, 429 secondary limit). That is an
     * expected, self-healing condition — never an error report and
     * never a self-test failure.
     */
    internal fun isRateLimited(httpStatus: Int): Boolean =
        httpStatus == 403 || httpStatus == 429

    /** True when [latest] (e.g. "v1.0.3") is newer than [current] (e.g. "1.0.2"). */
    fun isNewer(latest: String, current: String): Boolean {
        val l = latest.trimStart('v', 'V').split(".").map { it.toIntOrNull() ?: 0 }
        val c = current.trimStart('v', 'V').split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(l.size, c.size)
        for (i in 0 until n) {
            val a = l.getOrElse(i) { 0 }
            val b = c.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun currentVersion(context: Context): String {
        return try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.versionName ?: "0.0.0"
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_UPDATE_ERROR,
                "update", "current-version", throwable,
            )
            "0.0.0"
        }
    }

    fun cancelDownload() {
        downloadCancelled = true
    }

    /**
     * Downloads the APK with progress + cancellation, verifies the size
     * against Content-Length, then verifies the published SHA-256 BEFORE
     * install. Returns the verified file, or null (failure, cancellation,
     * size mismatch, missing digest, digest mismatch). A partial or
     * unverified file is deleted, never installed.
     */
    suspend fun downloadAndVerify(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        downloadCancelled = false
        var conn: HttpURLConnection? = null
        try {
            conn = URL(release.apkUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/vnd.android.package-archive")
            if (conn.responseCode != 200) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "download-http",
                    mapOf("httpStatus" to conn.responseCode.toString()),
                )
                return@withContext null
            }
            val total = conn.contentLengthLong
            val outFile = File(context.cacheDir, APK_FILE_NAME)
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        if (downloadCancelled) break
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        downloaded += read
                        // Post progress ONLY when the percent changes.
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(downloaded, total)
                            }
                        } else if (downloaded % (1024 * 1024) < 8192) {
                            onProgress(downloaded, total)
                        }
                    }
                    if (!downloadCancelled) onProgress(downloaded, total)
                }
            }
            if (downloadCancelled) {
                outFile.delete()
                return@withContext null // cancellation stays silent
            }
            // A truncated download must never be offered to the installer.
            if (total > 0 && outFile.length() != total) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "download-size-mismatch",
                    mapOf(
                        "downloadedBytes" to outFile.length().toString(),
                        "totalBytes" to total.toString(),
                    ),
                )
                outFile.delete()
                return@withContext null
            }
            // SHA-256 verification BEFORE install (strict: no digest = no install).
            if (!verifySha256(context, release, outFile)) {
                outFile.delete()
                return@withContext null
            }
            outFile
        } catch (e: Exception) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_UPDATE_ERROR,
                "update", "download", e,
            )
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) { }
        }
    }

    /**
     * Fetches the published `.sha256` file and compares it with the
     * downloaded APK's digest. The digest file may contain just the hex
     * hash, or the `hash  filename` form — both are accepted.
     * Returns false when the digest is missing or mismatched.
     */
    suspend fun verifySha256(context: Context, release: ReleaseInfo, apkFile: File): Boolean =
        withContext(Dispatchers.IO) {
            val shaUrl = release.sha256Url
            if (shaUrl.isNullOrBlank()) {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "missing-sha256",
                )
                return@withContext false
            }
            var conn: HttpURLConnection? = null
            try {
                conn = URL(shaUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                if (conn.responseCode != 200) {
                    ErrorReporter.reportTechnical(
                        context, ErrorReporter.TYPE_UPDATE_ERROR,
                        "update", "sha256-fetch-http",
                        mapOf("httpStatus" to conn.responseCode.toString()),
                    )
                    return@withContext false
                }
                val published = conn.inputStream.bufferedReader().use { it.readText() }
                    .trim().split(Regex("\\s+")).firstOrNull().orEmpty().lowercase()
                val digest = MessageDigest.getInstance("SHA-256")
                apkFile.inputStream().use { input ->
                    val buf = ByteArray(8192)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        digest.update(buf, 0, read)
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual == published && published.isNotEmpty()) {
                    true
                } else {
                    ErrorReporter.reportTechnical(
                        context, ErrorReporter.TYPE_UPDATE_ERROR,
                        "update", "sha256-mismatch",
                        mapOf("publishedDigestPresent" to published.isNotEmpty().toString()),
                    )
                    false
                }
            } catch (e: Exception) {
                ErrorReporter.reportThrowable(
                    context, ErrorReporter.TYPE_UPDATE_ERROR,
                    "update", "verify-sha256", e,
                )
                false
            } finally {
                try { conn?.disconnect() } catch (_: Exception) { }
            }
        }

    /**
     * Installs the downloaded APK with PackageInstaller (no uninstall, no
     * manual step). A session, not an ACTION_VIEW intent: the intent route
     * returns nothing and is what on-device install heuristics are tuned
     * against. Same signature = no confirmation, normally.
     */
    fun installApk(context: Context, apkFile: File): Boolean {
        return try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL
            )
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            apkFile.inputStream().use { input ->
                session.openWrite("package", 0, apkFile.length()).use { out ->
                    input.copyTo(out, 256 * 1024)
                }
            }
            val intent = Intent(context, UpdateInstallReceiver::class.java)
            val flags = PendingIntentFlags.updateCurrent()
            val pi = android.app.PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pi.intentSender)
            session.close()
            true
        } catch (e: Exception) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_INSTALL_ERROR,
                "update", "install-session", e,
                mapOf("apkBytes" to apkFile.length().toString()),
            )
            false
        }
    }

    /** FLAG_MUTABLE on API 31+ (the system fills in install-status extras). */
    private object PendingIntentFlags {
        fun updateCurrent(): Int {
            var flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or android.app.PendingIntent.FLAG_MUTABLE
            }
            return flags
        }
    }
}

/**
 * UpdateInstallReceiver — every install outcome has a message.
 * Register in the manifest (exported=false; it only receives our own
 * session result). STATUS_FAILURE_CONFLICT almost always means the
 * signing key changed — that is a release-process emergency, not a user
 * error (say so in the log).
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_SUCCESS ->
                Toast.makeText(context, R.string.update_installed, Toast.LENGTH_LONG).show()
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                ErrorReporter.reportTechnical(
                    context, ErrorReporter.TYPE_INSTALL_ERROR,
                    "update", "install-result",
                    mapOf(
                        "status" to status.toString(),
                        "signingConflict" to
                            (status == PackageInstaller.STATUS_FAILURE_CONFLICT).toString(),
                    ),
                )
                Toast.makeText(
                    context,
                    context.getString(R.string.update_install_failed) +
                        if (!message.isNullOrBlank()) ": $message" else "",
                    Toast.LENGTH_LONG
                ).show()
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Should not happen for same-signature updates; handle it anyway.
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirm != null) {
                    try {
                        context.startActivity(confirm)
                    } catch (throwable: Throwable) {
                        ErrorReporter.reportThrowable(
                            context, ErrorReporter.TYPE_INSTALL_ERROR,
                            "update", "pending-user-action", throwable,
                        )
                    }
                } else {
                    ErrorReporter.reportTechnical(
                        context, ErrorReporter.TYPE_INSTALL_ERROR,
                        "update", "pending-user-action-missing-intent",
                    )
                }
            }
        }
    }
}
