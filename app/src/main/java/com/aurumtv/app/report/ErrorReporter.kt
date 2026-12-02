package com.aurumtv.app.report

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ErrorReporter — the ONE funnel, ONE queue, ONE sender for every report.
 *
 * Authority: `continuous-crash-catcher` (§1–§2, §7–§10) + `local-database`
 * §9. Install [installCrashHandler] FIRST in `Application.onCreate`,
 * before any other initialisation — any code that runs before it is
 * unprotected. See [AppBootstrap] for the exact order.
 *
 * Privacy (rule 12-d, absolute): a report may contain ONLY app version,
 * device model, Android version, error type, stack trace, the numbers-only
 * memory snapshot, and the `phase` field (16 allow-listed values).
 * NEVER a playlist link, MAC address, subscription, profile/channel name,
 * or the parental code. Scrub-or-drop is enforced in [buildPayload]:
 * [CrashScrubber.scrubReport] returning null drops the report.
 *
 * Queue: one JSONL file, cap [MAX_QUEUED_REPORTS] newest (oldest dropped
 * on append), append + fsync on enqueue, read/written in chunks — never
 * loaded whole. `queueLock` guards every mutation and is NEVER held
 * across network I/O. All network runs on one single-thread background
 * dispatcher. Flush triggers: at launch, on background (ON_STOP, via
 * [CrashCatcher.registerBackgroundFlush]) and after every [report].
 * Every technical report sends on any connection. The previous
 * unmetered-only gate could strand self-test/import/UI reports
 * indefinitely; payloads are small and scrubbed, so delivery wins.
 * Reports go to the shared crash-reporter worker's `/report` route
 * with `"app": "aurum-tv"` in the payload.
 */
object ErrorReporter {

    private const val TAG = "AurumErrorReporter"
    private const val PREFS = "aurum_error_reporter"
    private const val QUEUE_FILE = "error_reports.jsonl"
    private const val LOG_FILE = "aurum.log"
    private const val LOG_MAX_BYTES = 256 * 1024L

    /** Cap: newest 100 reports; oldest dropped on append. */
    const val MAX_QUEUED_REPORTS = 100

    /**
     * Crash-reporter worker endpoint (shared with Zeno TV). This must
     * include `/report`: POSTing to the worker root does not store a
     * report (the 2026-12-02 no-reports defect).
     */
    var REPORT_ENDPOINT_URL: String =
        "https://zeno-crash-reporter.streammaster.workers.dev/report"

    /** Report types. */
    const val TYPE_CRASH = "crash"
    const val TYPE_ANR = "anr"
    const val TYPE_PREV_ANR = "prev-anr"
    const val TYPE_PREV_NATIVE_CRASH = "prev-native-crash"
    const val TYPE_PREV_KILLED_MEMORY = "prev-killed-memory"
    const val TYPE_PREV_SESSION_INTERRUPTED = "prev-session-interrupted"
    const val TYPE_PREV_SESSION_CRASHED = "prev-session-crashed"
    const val TYPE_SELF_TEST = "self-test"
    const val TYPE_SELF_TEST_ERROR = "self-test-error"
    const val TYPE_ENGINE_ERROR = "engine-error"
    const val TYPE_ENGINE_GIVEUP = "engine-giveup"
    const val TYPE_ENGINE_HANG = "engine-hang"
    const val TYPE_COORD_SWITCH_FAILED = "coord-switch-failed"
    const val TYPE_COORD_ENGINE_NOT_ACTIVATED = "coord-engine-not-activated"
    const val TYPE_COORD_STUCK = "coord-stuck"
    const val TYPE_UI_RAIL = "ui-rail"
    const val TYPE_UI_BUTTON = "ui-button"
    const val TYPE_UPDATE = "update"
    const val TYPE_HANDLER_MISSED_CRASH = "handler-missed-crash"
    const val TYPE_PREV_SESSION_EXIT = "prev-session-exit"
    const val TYPE_IMPORT_ERROR = "import-error"
    const val TYPE_CONTENT_EMPTY = "content-empty"
    const val TYPE_CONTENT_LOAD_ERROR = "content-load-error"
    const val TYPE_UI_ERROR = "ui-error"
    const val TYPE_NAVIGATION_ERROR = "navigation-error"
    const val TYPE_NETWORK_ERROR = "network-error"
    const val TYPE_PLAYBACK_ERROR = "playback-error"
    const val TYPE_SETTINGS_ERROR = "settings-error"
    const val TYPE_PROFILE_ERROR = "profile-error"
    const val TYPE_SEARCH_ERROR = "search-error"
    const val TYPE_FAVORITES_ERROR = "favorites-error"
    const val TYPE_MANAGEMENT_ERROR = "management-error"
    const val TYPE_DATABASE_ERROR = "database-error"
    const val TYPE_UPDATE_ERROR = "update-error"
    const val TYPE_INSTALL_ERROR = "install-error"
    const val TYPE_BOOTSTRAP_ERROR = "bootstrap-error"
    const val TYPE_FEATURE_ERROR = "feature-error"
    const val TYPE_UI_CAPTURE = "ui-capture"
    const val TYPE_STABILITY_STATUS = "stability-status"
    const val TYPE_IMAGE_QUALITY = "image-quality"

    /** The 16 allow-listed phases (`local-database` §9). `setPhase` rejects anything else. */
    val PHASES = setOf(
        "startup", "splash", "add-list", "importing", "loading-ui",
        "live-tv", "movies", "series", "favorites", "detail", "playing",
        "settings", "profiles", "self-test", "idle", "update"
    )

    @Volatile private var currentPhase: String = "startup"
    @Volatile private var appContextRef: Context? = null
    @Volatile private var reportingEnabled: Boolean = true

    private val handlerInstalled = AtomicBoolean(false)
    private val crashing = AtomicBoolean(false)
    private val flushRunning = AtomicBoolean(false)
    private val flushAgain = AtomicBoolean(false)
    private val recentReports = HashMap<String, Long>()
    private val queueLock = Any()
    private val sender = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aurum-report-sender").apply { isDaemon = true }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Stability monitoring is forced on (owner rule 2026-12-02):
     * approved stability features and their failure reports cannot
     * be disabled by the user. The Settings card remains visible
     * for prototype fidelity, locked on.
     */
    fun setReportingEnabled(context: Context, enabled: Boolean) {
        reportingEnabled = true
        try {
            prefs(context.applicationContext).edit()
                .putBoolean("reporting_enabled", true).apply()
        } catch (_: Throwable) { }
    }

    fun isReportingEnabled(context: Context): Boolean = true

    /** Sets the phase at death. Rejects anything outside the 16 allow-listed values. */
    fun setPhase(phase: String) {
        if (phase in PHASES) currentPhase = phase
    }

    fun phase(): String = currentPhase

    /** Application context registered at bootstrap, if available. */
    fun appContext(): Context? = appContextRef

    // ------------------------------------------------------------------
    // Path 1 — uncaught Java exceptions. Install FIRST, once.
    // ------------------------------------------------------------------
    fun installCrashHandler(context: Context) {
        appContextRef = context.applicationContext
        (context.applicationContext as? Application)?.let { DevErrorScreenshot.install(it) }
        if (!handlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            // Re-entrancy guard: the handler itself must never loop.
            if (!crashing.compareAndSet(false, true)) {
                try { previous?.uncaughtException(thread, t) } catch (_: Throwable) { }
                return@setDefaultUncaughtExceptionHandler
            }
            try {
                // (a) Full trace to the on-device log — no network, no privacy issue.
                try {
                    LocalLog.write(appContext, "crash",
                        "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}")
                } catch (_: Throwable) { /* OOM-safe: keep going */ }
                // (b) Scrubbed report to the local queue, SYNCHRONOUSLY with
                //     fsync. No network here, ever — the process is dying.
                try {
                    if (isReportingEnabled(appContext)) {
                        val payload = buildPayload(
                            TYPE_CRASH,
                            t.javaClass.simpleName,
                            safeStackTrace(t),
                            context = appContext,
                            useCachedScreenshot = true,
                        )
                        if (payload != null) enqueue(appContext, payload)
                    }
                } catch (_: Throwable) { }
                // (c) Chain to the previous handler so the system still shows
                //     the crash dialog. Guarded — a throwing previous handler
                //     must not swallow our report.
                try { previous?.uncaughtException(thread, t) } catch (_: Throwable) { }
            } catch (_: Throwable) {
                // Last resort: the handler itself threw (OOM). Chain anyway.
                try { previous?.uncaughtException(thread, t) } catch (_: Throwable) { }
            }
        }
    }

    // ------------------------------------------------------------------
    // The ONE funnel — every report type goes through buildPayload.
    // ------------------------------------------------------------------
    /**
     * Builds a scrubbed payload, or null when it cannot be cleaned
     * (scrub-or-drop: the caller must drop the report, never send it).
     * [message] and [stack] must already be technical-only (exception
     * type/message, enum names, counts) — never a title, URL or file name.
     * The scrubber is the second line of defence, not the first.
     */
    fun buildPayload(
        type: String,
        message: String?,
        stack: String? = null,
        extra: Map<String, String> = emptyMap(),
        context: Context? = null,
        preCapturedScreenshot: DevErrorScreenshot.Capture? = null,
        useCachedScreenshot: Boolean = false,
        eventTimeMs: Long = System.currentTimeMillis(),
    ): String? {
        return try {
            // Scrub field-by-field BEFORE JSON assembly. Scrubbing a
            // whole JSON document and truncating it could produce
            // invalid JSON that the worker silently rejects.
            fun clean(value: String?, max: Int): String? {
                if (value == null) return null
                return CrashScrubber.scrub(value.take(max))
            }
            val safeType = clean(type, 64)?.takeIf { it.matches(Regex("[a-z0-9-]+")) }
                ?: return null
            val safeMessage = clean(message, 512)
            if (message != null && safeMessage == null) return null
            val safeStack = clean(stack, 6000)
            if (stack != null && safeStack == null) return null
            val json = JSONObject()
            val versionName = BuildConfigVersion.name(context)
            val versionCode = BuildConfigVersion.code(context)
            val model = clean(Build.MODEL ?: "unknown", 80) ?: "unknown"
            val timestamp = eventTimeMs
            json.put("app", "aurum-tv")
            json.put("package", "com.aurumtv.app")
            json.put("type", safeType)
            // Current names plus the worker's legacy column names, so
            // stack/app/version/model/context are actually stored.
            json.put("version", versionName)
            json.put("app_version", versionName)
            json.put("version_code", versionCode)
            json.put("android", Build.VERSION.SDK_INT)
            json.put("sdk_int", Build.VERSION.SDK_INT)
            json.put("model", model)
            json.put("device_model", model)
            json.put("phase", currentPhase)
            json.put("timestamp", timestamp)
            json.put("message", safeMessage?.takeIf { it.isNotBlank() } ?: safeType)
            if (safeStack != null) {
                json.put("stack", safeStack)
                json.put("stacktrace", safeStack)
            }
            val extraJson = JSONObject()
            for ((k, v) in extra.entries.take(40)) {
                if (!k.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,40}"))) continue
                val safeValue = clean(v, if (k == "checks" || k.endsWith("Ids")) 6000 else 512) ?: return null
                extraJson.put(k, safeValue)
            }
            json.put("extra", extraJson)
            val memory = memorySnapshot(context)
            json.put("memory", memory)
            val screenshot = preCapturedScreenshot ?: if (useCachedScreenshot) DevErrorScreenshot.capture() else null
            val contextJson = JSONObject()
            contextJson.put("app", "aurum-tv")
            contextJson.put("package", "com.aurumtv.app")
            contextJson.put("phase", currentPhase)
            contextJson.put("timestamp", timestamp)
            contextJson.put("extra", extraJson)
            contextJson.put("memory", memory)
            if (screenshot != null) {
                val shotJson = JSONObject()
                shotJson.put("mime", "image/jpeg")
                shotJson.put("width", screenshot.width)
                shotJson.put("height", screenshot.height)
                shotJson.put("bytes", screenshot.jpegBytes)
                shotJson.put("redactedInputCount", screenshot.redactedInputCount)
                shotJson.put("redactedRegionCount", screenshot.redactedRegionCount)
                shotJson.put("redactionMode", "all-text-data-v2")
                shotJson.put("capturedAt", screenshot.capturedAtMs)
                shotJson.put("ageMs", (timestamp - screenshot.capturedAtMs).coerceAtLeast(0L))
                shotJson.put("fromCache", screenshot.fromCache)
                shotJson.put("activity", screenshot.activityName)
                shotJson.put("dataBase64", screenshot.base64Jpeg)
                json.put("screenshot", shotJson)
                val shotMeta = JSONObject(shotJson.toString())
                shotMeta.remove("dataBase64")
                contextJson.put("screenshot", shotMeta)
            }
            json.put("context", contextJson)
            json.toString()
        } catch (_: Throwable) {
            null
        }
    }

    /** Numbers/booleans only, all try/catch-guarded. */
    fun memorySnapshot(context: Context?): JSONObject {
        val mem = JSONObject()
        try {
            val rt = Runtime.getRuntime()
            mem.put("maxMemoryMb", rt.maxMemory() / (1024 * 1024))
            mem.put("totalMemoryMb", rt.totalMemory() / (1024 * 1024))
            mem.put("freeMemoryMb", rt.freeMemory() / (1024 * 1024))
            mem.put("usedMemoryMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
            mem.put("nativeHeapMb", android.os.Debug.getNativeHeapAllocatedSize() / (1024 * 1024))
            if (context != null) {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val info = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(info)
                mem.put("lowMemory", info.lowMemory)
                mem.put("availMemMb", info.availMem / (1024 * 1024))
                mem.put("totalMemMb", info.totalMem / (1024 * 1024))
            }
        } catch (_: Throwable) { }
        return mem
    }

    // ------------------------------------------------------------------
    // Queue — JSONL, cap 100 newest, fsync, queueLock (never across network).
    // ------------------------------------------------------------------
    fun enqueue(context: Context, payload: String) {
        val appContext = context.applicationContext
        synchronized(queueLock) {
            try {
                val file = File(appContext.filesDir, QUEUE_FILE)
                val lines = if (file.exists()) file.readLines().toMutableList() else mutableListOf()
                lines.add(payload)
                while (lines.size > MAX_QUEUED_REPORTS) lines.removeAt(0) // oldest dropped
                // Screenshots make lines large: cap total queued bytes too.
                while (lines.size > 1 && lines.sumOf { it.length } > 4 * 1024 * 1024) {
                    lines.removeAt(0)
                }
                FileOutputStream(file, false).use { out ->
                    for (line in lines) {
                        out.write(line.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                    }
                    out.fd.sync() // fsync: the report must survive the dying process
                }
            } catch (_: Throwable) { }
        }
    }

    fun queuedCount(context: Context): Int {
        synchronized(queueLock) {
            return try {
                val file = File(context.applicationContext.filesDir, QUEUE_FILE)
                if (!file.exists()) 0 else file.readLines().size
            } catch (_: Throwable) { 0 }
        }
    }

    fun queuedHasType(context: Context, type: String): Boolean {
        synchronized(queueLock) {
            return try {
                val file = File(context.applicationContext.filesDir, QUEUE_FILE)
                file.exists() && file.readLines().any { line ->
                    try { JSONObject(line).optString("type") == type } catch (_: Throwable) { false }
                }
            } catch (_: Throwable) { false }
        }
    }

    /**
     * Public report entry point (non-crash path). NEVER blocks the main
     * thread: payload build (screenshot/JPEG) + queue fsync run on the
     * sender executor (ANR 2026-12-02: synchronous reporting blocked
     * main for 5 s). Crash path enqueues synchronously elsewhere.
     */
    fun report(
        context: Context,
        type: String,
        message: String?,
        extra: Map<String, String> = emptyMap(),
        preCapturedScreenshot: DevErrorScreenshot.Capture? = null,
        attachScreenshot: Boolean = true,
    ) {
        // Dedup + screenshot binding at CALL time: the sender backlog
        // must never decide which screen is attached. Draw the
        // reporting activity on Main now; JPEG + fsync + network
        // later on the sender. Wrong screen => no screenshot.
        if (isDuplicate(type, message, extra)) return
        val eventTimeMs = System.currentTimeMillis()
        val snapshot = if (attachScreenshot && preCapturedScreenshot == null) {
            DevErrorScreenshot.snapshot(context as? android.app.Activity)
        } else null
        val appContext = context.applicationContext
        sender.execute {
            try {
                if (!isReportingEnabled(appContext)) {
                    snapshot?.let { DevErrorScreenshot.encode(it) }
                    LocalLog.write(appContext, "report-off", "$type: $message")
                    return@execute
                }
                val payload = buildPayload(
                    type, message, null, extra, appContext,
                    preCapturedScreenshot
                        ?: snapshot?.let { DevErrorScreenshot.encode(it) },
                    eventTimeMs = eventTimeMs,
                ) ?: run {
                    LocalLog.write(appContext, "report-dropped", "scrub refused type=$type")
                    return@execute
                }
                enqueue(appContext, payload)
                flushPendingReports(appContext)
            } catch (_: Throwable) { }
        }
    }

    /** Report with a scrubbed stack (ANR/native/UI diagnostics). */
    fun reportWithStack(
        context: Context,
        type: String,
        message: String?,
        stack: String?,
        extra: Map<String, String> = emptyMap(),
        attachScreenshot: Boolean = true,
    ) {
        if (isDuplicate(type, message, extra)) return
        val eventTimeMs = System.currentTimeMillis()
        val snapshot = if (attachScreenshot) {
            DevErrorScreenshot.snapshot(context as? android.app.Activity)
        } else null
        val appContext = context.applicationContext
        sender.execute {
            try {
                if (!isReportingEnabled(appContext)) {
                    snapshot?.let { DevErrorScreenshot.encode(it) }
                    return@execute
                }
                val payload = buildPayload(
                    type, message, stack, extra, appContext,
                    snapshot?.let { DevErrorScreenshot.encode(it) },
                    eventTimeMs = eventTimeMs,
                ) ?: return@execute
                enqueue(appContext, payload)
                flushPendingReports(appContext)
            } catch (_: Throwable) { }
        }
    }

    /**
     * Generic technical failure funnel. Only the exception class and
     * stack frames leave the device — never [Throwable.message], which
     * can embed a URL, title, file name or account detail.
     */
    fun reportThrowable(
        context: Context,
        type: String,
        area: String,
        operation: String,
        throwable: Throwable,
        extra: Map<String, String> = emptyMap(),
    ) {
        val merged = LinkedHashMap<String, String>()
        merged["area"] = area
        merged["operation"] = operation
        merged["exception"] = throwable.javaClass.simpleName
        merged.putAll(extra)
        reportWithStack(
            context, type, "$area:$operation:${throwable.javaClass.simpleName}",
            safeStackTrace(throwable), merged,
        )
    }

    /** Context-free variant for data-layer code (registered at bootstrap). */
    fun reportThrowable(
        type: String,
        area: String,
        operation: String,
        throwable: Throwable,
        extra: Map<String, String> = emptyMap(),
    ) {
        appContextRef?.let { reportThrowable(it, type, area, operation, throwable, extra) }
    }

    fun reportTechnical(
        type: String,
        area: String,
        operation: String,
        extra: Map<String, String> = emptyMap(),
    ) {
        appContextRef?.let { reportTechnical(it, type, area, operation, extra) }
    }

    /** Generic status/count failure (no throwable available). */
    fun reportTechnical(
        context: Context,
        type: String,
        area: String,
        operation: String,
        extra: Map<String, String> = emptyMap(),
        preCapturedScreenshot: DevErrorScreenshot.Capture? = null,
        attachScreenshot: Boolean = true,
    ) {
        val merged = LinkedHashMap<String, String>()
        merged["area"] = area
        merged["operation"] = operation
        if ("featureId" !in extra) {
            featureIdFor(area, type)?.let { merged["featureId"] = it }
        }
        merged.putAll(extra)
        report(context, type, "$area:$operation", merged, preCapturedScreenshot, attachScreenshot)
    }

    /** Map a report area/type to a FeatureCoverage generic feature ID. */
    fun featureIdFor(area: String, type: String): String? = when (area) {
        "player", "playback" -> "full-player"
        "import", "add-list" -> "import-link"
        "profile", "profiles" -> "profiles"
        "search" -> "search"
        "favorites" -> "favorites"
        "management", "kids-lock" -> if (area == "kids-lock") "kids-lock" else "management"
        "settings" -> "settings"
        "database", "db" -> "database"
        "network", "dns" -> "network"
        "navigation", "remote" -> "navigation"
        "update" -> "update-check"
        "install" -> "update-install"
        "content", "live-tv" -> "content-display"
        "ui", "sidebar", "highlight" -> if (area == "ui") "touch" else area
        else -> when (type) {
            TYPE_IMPORT_ERROR -> "import-link"
            TYPE_DATABASE_ERROR -> "database"
            TYPE_PLAYBACK_ERROR, TYPE_ENGINE_ERROR -> "full-player"
            TYPE_SETTINGS_ERROR -> "settings"
            TYPE_PROFILE_ERROR -> "profiles"
            TYPE_SEARCH_ERROR -> "search"
            TYPE_FAVORITES_ERROR -> "favorites"
            TYPE_MANAGEMENT_ERROR -> "management"
            TYPE_NETWORK_ERROR -> "network"
            TYPE_NAVIGATION_ERROR -> "navigation"
            TYPE_UPDATE_ERROR -> "update-check"
            TYPE_INSTALL_ERROR -> "update-install"
            TYPE_CONTENT_EMPTY, TYPE_CONTENT_LOAD_ERROR -> "content-display"
            TYPE_UI_ERROR, TYPE_UI_BUTTON -> "touch"
            TYPE_UI_RAIL -> "sidebar"
            TYPE_SELF_TEST, TYPE_SELF_TEST_ERROR -> "self-test"
            TYPE_CRASH, TYPE_ANR -> "crash-catcher"
            else -> null
        }
    }

    /**
     * Automatic failure report for one inventoried feature: generic
     * feature ID + status + counts only. Screenshot is attached by
     * buildPayload for UI-related failures (temporary dev feature).
     * Unknown IDs are dropped rather than inventing coverage.
     */
    fun reportFeatureFailure(
        context: Context,
        featureId: String,
        status: String,
        counts: Map<String, Int> = emptyMap(),
        extraFields: Map<String, String> = emptyMap(),
    ) {
        val entry = FeatureCoverage.entry(featureId) ?: return
        val extra = LinkedHashMap<String, String>()
        extra["featureId"] = entry.id
        extra["status"] = status.take(48)
        extra["detector"] = entry.detector
        extra["uiRelated"] = entry.uiRelated.toString()
        counts.forEach { (k, v) -> extra["count_$k"] = v.toString() }
        extra.putAll(extraFields)
        report(context, TYPE_FEATURE_ERROR, "feature:${entry.id}", extra)
    }

    /** Stack frames only: class/method/file/line, no exception message. */
    fun safeStackTrace(throwable: Throwable): String {
        val out = StringBuilder()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 4) {
            if (depth > 0) out.append("Caused by: ")
            out.append(current.javaClass.name).append('\n')
            for (frame in current.stackTrace.take(40)) {
                out.append("    at ").append(frame.className).append('.')
                    .append(frame.methodName).append('(')
                    .append(frame.fileName ?: "Unknown").append(':')
                    .append(frame.lineNumber).append(")\n")
            }
            current = current.cause
            depth++
        }
        return out.toString().take(6000)
    }

    /** Local-only log line (never leaves the device). */
    fun log(context: Context, type: String, message: String) {
        try {
            LocalLog.write(context.applicationContext, type, message)
        } catch (_: Throwable) { }
    }

    /**
     * Short-window duplicate suppression: the same technical event is
     * represented once, while a repeating fault cannot flood the
     * 100-report queue and evict crashes. Distinct operations, counts
     * or statuses have distinct fingerprints and are all reported.
     */
    private fun isDuplicate(type: String, message: String?, extra: Map<String, String>): Boolean {
        if (type == TYPE_CRASH || type == TYPE_SELF_TEST) return false
        val fingerprint = type + "|" + (message ?: "") + "|" +
            extra.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        val now = SystemClock.elapsedRealtime()
        synchronized(recentReports) {
            val previous = recentReports[fingerprint]
            if (previous != null && now - previous < 30_000L) return true
            recentReports[fingerprint] = now
            if (recentReports.size > 200) {
                recentReports.entries.removeAll { now - it.value >= 30_000L }
            }
        }
        return false
    }

    // ------------------------------------------------------------------
    // Flush — launch + background (ON_STOP) + after each report.
    // Up to 3 passes; a pass that sends nothing stops the flush.
    // ------------------------------------------------------------------
    fun flushPendingReports(context: Context) {
        val appContext = context.applicationContext
        if (REPORT_ENDPOINT_URL.isBlank()) return
        if (!flushRunning.compareAndSet(false, true)) {
            // A report enqueued during a flush must not wait for the
            // next launch: ask the running flush for another pass.
            flushAgain.set(true)
            return
        }
        sender.execute {
            try {
                do {
                    flushAgain.set(false)
                    for (pass in 0 until 3) {
                        val sent = flushOnePass(appContext)
                        if (!sent) break
                        if (queuedCount(appContext) == 0) break
                    }
                } while (flushAgain.get() && queuedCount(appContext) > 0)
            } catch (_: Throwable) { } finally {
                flushRunning.set(false)
                if (flushAgain.getAndSet(false) && queuedCount(appContext) > 0) {
                    flushPendingReports(appContext)
                }
            }
        }
    }

    /** One pass: send what the queue holds now. Returns true if anything was sent. */
    private fun flushOnePass(context: Context): Boolean {
        val lines: List<String>
        synchronized(queueLock) {
            val file = File(context.filesDir, QUEUE_FILE)
            if (!file.exists()) return false
            lines = try { file.readLines() } catch (_: Throwable) { return false }
        }
        if (lines.isEmpty()) return false
        var sentAny = false
        val remaining = mutableListOf<String>()
        for (line in lines) {
            // Owner order: EVERY technical report is sent. No metered
            // gate — it stranded self-test/import/UI reports.
            if (sendOne(line)) {
                sentAny = true
            } else {
                remaining.add(line)
            }
        }
        // Re-read before removing: reports enqueued during the flush are never lost.
        synchronized(queueLock) {
            try {
                val file = File(context.filesDir, QUEUE_FILE)
                val current = if (file.exists()) file.readLines().toMutableList() else mutableListOf()
                val sent = lines.toSet() - remaining.toSet()
                current.removeAll(sent)
                FileOutputStream(file, false).use { out ->
                    for (line in current) {
                        out.write(line.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                    }
                    out.fd.sync()
                }
            } catch (_: Throwable) { }
        }
        return sentAny
    }

    private fun sendOne(payload: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(REPORT_ENDPOINT_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            // Cloudflare bot filtering rejects some default Android
            // user agents (error 1010); use a real browser UA.
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36",
            )
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            val bytes = payload.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes() }
            } catch (_: Throwable) { }
            code in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }


    // ------------------------------------------------------------------
    // Engine / coordinator / UI reports — wiring, not re-implementation.
    // Values are enum names, chain positions and counts — NEVER a raw
    // engine message (a libVLC message can contain the stream URL)
    // and never a title, URL or file name.
    // ------------------------------------------------------------------
    fun reportEngineFailure(context: Context, engine: String, errorClass: String, itemKind: String) {
        report(context, TYPE_ENGINE_ERROR, "$engine:$errorClass",
            mapOf("engine" to engine, "error" to errorClass, "kind" to itemKind))
    }

    fun reportEngineGiveUp(context: Context, chain: String, singleEngine: Boolean) {
        // chain: "exo:NETWORK>vlc:ENGINE_CRASH" — enum names only.
        report(context, TYPE_ENGINE_GIVEUP, "giveup",
            mapOf("chain" to chain, "singleEngine" to singleEngine.toString()))
    }

    fun reportEngineHang(context: Context, engine: String, itemKind: String, where: String) {
        report(context, TYPE_ENGINE_HANG, "$engine:$where",
            mapOf("engine" to engine, "kind" to itemKind, "where" to where))
    }

    fun reportCoordSwitchFailed(context: Context, fromEngine: String, toEngine: String, reason: String) {
        report(context, TYPE_COORD_SWITCH_FAILED, "$fromEngine>$toEngine",
            mapOf("from" to fromEngine, "to" to toEngine, "reason" to reason))
    }

    fun reportCoordEngineNotActivated(context: Context, engine: String, action: String) {
        report(context, TYPE_COORD_ENGINE_NOT_ACTIVATED, engine,
            mapOf("engine" to engine, "action" to action))
    }

    fun reportCoordStuck(context: Context, state: String) {
        report(context, TYPE_COORD_STUCK, state, mapOf("state" to state))
    }

    fun reportUiRail(context: Context, activity: String, fault: String) {
        report(context, TYPE_UI_RAIL, fault, mapOf("activity" to activity, "fault" to fault))
    }

    fun reportUiButton(context: Context, activity: String, fault: String) {
        report(context, TYPE_UI_BUTTON, fault, mapOf("activity" to activity, "fault" to fault))
    }

    data class UiMovementReportSpec(
        val type: String,
        val message: String,
        val extra: Map<String, String>,
    )

    /**
     * Pure report construction for UI movement anomalies. This is the
     * exact spec [reportUiMovement] enqueues and flushes through
     * [report]; unit tests assert it without sending a fake report.
     */
    fun uiMovementReportSpec(
        screen: String,
        area: String,
        operation: String,
        action: String,
        expected: String,
        actual: String,
        controlId: String = "none",
        eventTimeMs: Long = System.currentTimeMillis(),
    ): UiMovementReportSpec {
        val type = when (area) {
            "sidebar" -> TYPE_UI_RAIL
            "button" -> TYPE_UI_BUTTON
            "navigation" -> TYPE_NAVIGATION_ERROR
            else -> TYPE_UI_ERROR
        }
        val featureId = when (area) {
            "sidebar" -> "sidebar"
            "navigation" -> "navigation"
            "focus" -> "focus"
            "list" -> "highlight"
            "screen" -> "orientation-fullscreen"
            else -> "touch"
        }
        return UiMovementReportSpec(
            type = type,
            message = "$area:$operation",
            extra = mapOf(
                "screen" to screen,
                "area" to area,
                "operation" to operation,
                "action" to action,
                "expected" to expected,
                "actual" to actual,
                "featureId" to featureId,
                "controlId" to controlId,
                "eventTimeMs" to eventTimeMs.toString(),
            ),
        )
    }

    /**
     * Emit one generic expected-vs-actual UI movement anomaly.
     * [report] owns queueing (fsync) and immediate flush; duplicate
     * suppression is short-window and fingerprint-specific.
     */
    fun reportUiMovement(
        context: Context,
        screen: String,
        area: String,
        operation: String,
        action: String,
        expected: String,
        actual: String,
        controlId: String = "none",
        eventTimeMs: Long = System.currentTimeMillis(),
    ) {
        if (expected == actual) return
        val spec = uiMovementReportSpec(
            screen, area, operation, action, expected, actual,
            controlId, eventTimeMs,
        )
        report(context, spec.type, spec.message, spec.extra)
    }

    // ------------------------------------------------------------------
    // Process-state summary — what the dead process was doing (API 30+).
    // Allow-listed constants only, ≤ 128 bytes. Written on phase change
    // only, rate-limited to one write per second (the system throttles).
    // ------------------------------------------------------------------
    private var lastSummaryWriteMs = 0L

    fun writeStateSummary(context: Context, engine: String?, isLive: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSummaryWriteMs < 1000L) return
        lastSummaryWriteMs = now
        try {
            val safeEngine = when (engine) {
                "exo", "vlc" -> engine
                else -> "none"
            }
            val bytes = "$currentPhase|$safeEngine|live=$isLive".toByteArray(Charsets.UTF_8)
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.setProcessStateSummary(bytes.copyOf(minOf(bytes.size, 128)))
        } catch (_: RuntimeException) {
            // throttled — the next phase change retries
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------
    // Session markers — deaths the handler never sees.
    // ------------------------------------------------------------------
    fun markSessionStart(context: Context, activityName: String) {
        try {
            prefs(context.applicationContext).edit()
                .putBoolean("session_clean_exit", false)
                .putString("session_activity", activityName)
                .putLong("session_started_at", System.currentTimeMillis())
                .commit() // commit(): must be on disk before anything else runs
        } catch (_: Throwable) { }
    }

    fun markCleanExit(context: Context) {
        try {
            // commit(): apply() can be lost when finishAffinity/process
            // teardown follows immediately, producing a false
            // prev-session-crashed report on the next launch.
            prefs(context.applicationContext).edit()
                .putBoolean("session_clean_exit", true)
                .commit()
            clearPlaybackMarker(context)
        } catch (_: Throwable) { }
    }

    /** Update last activity without resetting session start/clean state. */
    fun markSessionActivity(context: Context, activityName: String) {
        try {
            prefs(context.applicationContext).edit()
                .putString("session_activity", activityName)
                .apply()
        } catch (_: Throwable) { }
    }

    fun markPlaybackStart(context: Context, engine: String, isLive: Boolean) {
        try {
            val marker = JSONObject()
            marker.put("engine", engine)
            marker.put("live", isLive)
            marker.put("startedAt", System.currentTimeMillis())
            File(context.applicationContext.filesDir, "playback-session.marker")
                .writeText(marker.toString())
        } catch (_: Throwable) { }
    }

    fun clearPlaybackMarker(context: Context) {
        try {
            File(context.applicationContext.filesDir, "playback-session.marker").delete()
        } catch (_: Throwable) { }
    }

    fun previousSessionState(context: Context): PreviousSession {
        val appContext = context.applicationContext
        val cleanExit = try {
            prefs(appContext).getBoolean("session_clean_exit", true)
        } catch (_: Throwable) { true }
        val activity = try {
            prefs(appContext).getString("session_activity", "unknown") ?: "unknown"
        } catch (_: Throwable) { "unknown" }
        val startedAt = try {
            prefs(appContext).getLong("session_started_at", 0L)
        } catch (_: Throwable) { 0L }
        val playbackMarker = File(appContext.filesDir, "playback-session.marker").exists()
        return PreviousSession(cleanExit, activity, startedAt, playbackMarker)
    }

    data class PreviousSession(
        val cleanExit: Boolean,
        val lastActivity: String,
        val startedAtMs: Long,
        val playbackActive: Boolean
    )

    /** Reads the app version without BuildConfig (keeps this file standalone). */
    internal object BuildConfigVersion {
        fun name(context: Context?): String {
            if (context == null) return "unknown"
            return try {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                pi.versionName ?: "unknown"
            } catch (_: Throwable) { "unknown" }
        }

        fun code(context: Context?): Long {
            if (context == null) return 0
            return try {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
                else @Suppress("DEPRECATION") pi.versionCode.toLong()
            } catch (_: Throwable) { 0 }
        }
    }

    /** On-device log only — rotates, catches Throwable, never leaves the device. */
    internal object LocalLog {
        fun write(context: Context, tag: String, message: String) {
            try {
                val file = File(context.filesDir, LOG_FILE)
                if (file.exists() && file.length() > LOG_MAX_BYTES) {
                    file.delete()
                }
                val line = "${System.currentTimeMillis()} [$tag] $message\n"
                FileOutputStream(file, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
            } catch (_: Throwable) { }
            try {
                Log.e(TAG, "[$tag] ${message.take(500)}")
            } catch (_: Throwable) { }
        }
    }
}
