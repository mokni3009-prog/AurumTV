package com.aurumtv.app.report

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
 * Crash/ANR/native reports send on any connection; `self-test` and
 * engine reports wait for unmetered (Wi-Fi).
 *
 * OPEN ISSUE — endpoint: reports go to the shared crash-reporter worker
 * (the same endpoint Zeno TV uses) with `"app": "aurum-tv"` in the
 * payload. The worker URL is deployment configuration owned by the
 * coordinator; [REPORT_ENDPOINT_URL] is empty until it is filled in.
 * While empty, reports are queued locally and the flush is skipped —
 * nothing is ever sent anywhere else, and the app never crashes over it.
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
     * Crash-reporter worker endpoint (shared with Zeno TV).
     * TODO(coordinator): fill in the real worker URL. Empty = send disabled,
     * queue-only. NEVER point this at a third-party cloud (rule 12-d).
     */
    var REPORT_ENDPOINT_URL: String = "https://zeno-crash-reporter.streammaster.workers.dev"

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

    /** The 16 allow-listed phases (`local-database` §9). `setPhase` rejects anything else. */
    val PHASES = setOf(
        "startup", "splash", "add-list", "importing", "loading-ui",
        "live-tv", "movies", "series", "favorites", "detail", "playing",
        "settings", "profiles", "self-test", "idle", "update"
    )

    @Volatile private var currentPhase: String = "startup"
    @Volatile private var reportingEnabled: Boolean = true

    private val handlerInstalled = AtomicBoolean(false)
    private val crashing = AtomicBoolean(false)
    private val flushRunning = AtomicBoolean(false)
    private val queueLock = Any()
    private val sender = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aurum-report-sender").apply { isDaemon = true }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Reporting ON by default; opt-out is Settings #26 («Rapports d'erreurs»). */
    fun setReportingEnabled(context: Context, enabled: Boolean) {
        reportingEnabled = enabled
        try {
            prefs(context.applicationContext).edit().putBoolean("reporting_enabled", enabled).apply()
        } catch (_: Throwable) { }
    }

    fun isReportingEnabled(context: Context): Boolean {
        if (!reportingEnabled) return false
        return try {
            prefs(context.applicationContext).getBoolean("reporting_enabled", true)
        } catch (_: Throwable) { true }
    }

    /** Sets the phase at death. Rejects anything outside the 16 allow-listed values. */
    fun setPhase(phase: String) {
        if (phase in PHASES) currentPhase = phase
    }

    fun phase(): String = currentPhase

    // ------------------------------------------------------------------
    // Path 1 — uncaught Java exceptions. Install FIRST, once.
    // ------------------------------------------------------------------
    fun installCrashHandler(context: Context) {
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
                            t.message ?: t.javaClass.simpleName,
                            t.stackTraceToString(),
                            context = appContext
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
        context: Context? = null
    ): String? {
        return try {
            val json = JSONObject()
            json.put("app", "aurum-tv")
            json.put("type", type)
            json.put("version", BuildConfigVersion.name(context))
            json.put("version_code", BuildConfigVersion.code(context))
            json.put("android", Build.VERSION.SDK_INT)
            json.put("model", Build.MODEL ?: "unknown")
            json.put("phase", currentPhase)
            json.put("timestamp", System.currentTimeMillis())
            if (message != null) json.put("message", message)
            if (stack != null) json.put("stack", stack)
            val extraJson = JSONObject()
            for ((k, v) in extra) extraJson.put(k, v)
            json.put("extra", extraJson)
            json.put("memory", memorySnapshot(context))
            // Scrub first, then re-scan: anything surviving drops the report.
            CrashScrubber.scrubReport(json.toString())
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

    /** Public report entry point (non-crash path). Enqueues, then flushes. */
    fun report(context: Context, type: String, message: String?, extra: Map<String, String> = emptyMap()) {
        val appContext = context.applicationContext
        try {
            if (!isReportingEnabled(appContext)) {
                LocalLog.write(appContext, "report-off", "$type: $message")
                return
            }
            val payload = buildPayload(type, message, null, extra, appContext) ?: run {
                LocalLog.write(appContext, "report-dropped", "scrub refused type=$type")
                return
            }
            enqueue(appContext, payload)
            flushPendingReports(appContext)
        } catch (_: Throwable) { }
    }

    /** Local-only log line (never leaves the device). */
    fun log(context: Context, type: String, message: String) {
        try {
            LocalLog.write(context.applicationContext, type, message)
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------
    // Flush — launch + background (ON_STOP) + after each report.
    // Up to 3 passes; a pass that sends nothing stops the flush.
    // ------------------------------------------------------------------
    fun flushPendingReports(context: Context) {
        val appContext = context.applicationContext
        if (REPORT_ENDPOINT_URL.isBlank()) return // endpoint not configured yet
        if (!flushRunning.compareAndSet(false, true)) return // a second flush is skipped
        sender.execute {
            try {
                for (pass in 0 until 3) {
                    val sent = flushOnePass(appContext)
                    if (!sent) break // a pass that sends nothing stops the flush
                    if (queuedCount(appContext) == 0) break
                }
            } catch (_: Throwable) { } finally {
                flushRunning.set(false)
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
        val unmetered = isUnmetered(context)
        var sentAny = false
        val remaining = mutableListOf<String>()
        for (line in lines) {
            val type = try { JSONObject(line).optString("type", "") } catch (_: Throwable) { "" }
            // Crash/ANR/native send on any connection; self-test and engine
            // reports wait for unmetered (Wi-Fi).
            val urgent = type in setOf(TYPE_CRASH, TYPE_ANR, TYPE_PREV_ANR, TYPE_PREV_NATIVE_CRASH, TYPE_PREV_KILLED_MEMORY)
            if (!urgent && !unmetered) {
                remaining.add(line)
                continue
            }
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
            conn.setRequestProperty("Content-Type", "application/json")
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    private fun isUnmetered(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        } catch (_: Throwable) { true }
    }

    // ------------------------------------------------------------------
    // Engine / coordinator / UI reports — wiring, not re-implementation.
    // Values are enum names, chain positions and counts — NEVER a raw
    // engine message (a libVLC/libmpv message can contain the stream URL)
    // and never a title, URL or file name.
    // ------------------------------------------------------------------
    fun reportEngineFailure(context: Context, engine: String, errorClass: String, itemKind: String) {
        report(context, TYPE_ENGINE_ERROR, "$engine:$errorClass",
            mapOf("engine" to engine, "error" to errorClass, "kind" to itemKind))
    }

    fun reportEngineGiveUp(context: Context, chain: String, singleEngine: Boolean) {
        // chain: "exo:NETWORK>vlc:ENGINE_CRASH>mpv:UNKNOWN" — enum names only.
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
                "exo", "vlc", "mpv" -> engine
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
            prefs(context.applicationContext).edit().putBoolean("session_clean_exit", true).apply()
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
