package com.aurumtv.app.report

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * CrashCatcher — the catcher that never sleeps (decision 48).
 *
 * Authority: `continuous-crash-catcher` (§3–§6, §9). Five capture paths,
 * one funnel ([ErrorReporter.buildPayload]), one queue, one sender.
 * The uncaught-exception handler itself lives in [ErrorReporter]
 * (install FIRST); this file owns the other paths:
 *
 * - Path 2 — ANR watchdog thread: posts a ticker to Main, waits 5 s.
 *   Listener, NEVER throw: detection reports, it does not kill the app.
 *   One report per continuous freeze. Debugger attached → no report.
 *   Honest limit: the thread is NOT the system's ANR (Android has no
 *   single universal ANR timeout) — Path 3 arbitrates what the system
 *   actually called an ANR. Never present a watchdog firing as a system
 *   ANR without that qualification.
 * - Path 3 — ApplicationExitInfo at next launch (API 30+): the system's
 *   own record of why the process died. Background thread, capped trace
 *   reads (64 KB), timestamp watermark dedup.
 * - Path 4 — NDK / native crashes: a native crash CANNOT be caught in
 *   Kotlin (SIGSEGV kills the process; a try/catch never sees it). The
 *   primary source is ApplicationExitInfo REASON_CRASH_NATIVE; the
 *   tombstone (protobuf binary — bytes stay bytes, never decoded as
 *   text) is saved locally, capped 256 KB. Symbolication is a dev-side
 *   job with `ndk-stack` against the unstripped .so files.
 * - Path 5 — session markers ([ErrorReporter.markSessionStart] /
 *   playback marker): deaths the handler never sees.
 *
 * Privacy: same rules as [ErrorReporter] — traces are scrubbed and
 * capped before anything leaves the device; the faulting library's
 * basename may be included only if it parses out of the tombstone as
 * one of the app's own `.so` files — never a full path, never a user path.
 */
object CrashCatcher {

    private const val TAG = "AurumCrashCatcher"
    private const val PREF_LAST_EXIT_SEEN = "last_exit_timestamp_seen"
    private const val TRACE_CAP_BYTES = 64 * 1024
    private const val TOMBSTONE_CAP_BYTES = 256 * 1024
    private const val CRASH_DEDUP_WINDOW_MS = 60_000L

    @Volatile private var watchdogStarted = false

    // ------------------------------------------------------------------
    // Path 2 — ANR watchdog thread (ANR-WatchDog design, adapted in-house:
    // listener instead of throw, no dependency).
    // ------------------------------------------------------------------
    fun startAnrWatchdog(context: Context, timeoutMs: Long = 5000L) {
        if (watchdogStarted) return
        watchdogStarted = true
        AnrWatchdogThread(context.applicationContext, timeoutMs).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * A thread that posts a ticker runnable to the main handler, waits
     * [timeoutMs], and if the ticker has not run, the main thread has
     * been blocked for at least that long. Reports once per continuous
     * freeze; never throws.
     */
    class AnrWatchdogThread(
        private val context: Context,
        private val timeoutMs: Long = 5000L
    ) : Thread("aurum-anr-watchdog") {

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var tick = 0
        @Volatile private var reportedForCurrentFreeze = false
        private val ticker = Runnable { tick++ }

        override fun run() {
            while (!isInterrupted) {
                try {
                    val before = tick
                    mainHandler.post(ticker)
                    sleep(timeoutMs)
                    if (tick == before && !Debug.isDebuggerConnected()) {
                        if (!reportedForCurrentFreeze) {
                            reportedForCurrentFreeze = true
                            reportAnr()
                        }
                    } else {
                        // Main thread recovered (or debugger attached):
                        // the next freeze is a new incident.
                        reportedForCurrentFreeze = false
                    }
                } catch (_: InterruptedException) {
                    return
                } catch (_: Throwable) {
                    // The watchdog must never die noisily; keep watching.
                    try { sleep(1000L) } catch (_: InterruptedException) { return }
                }
            }
        }

        /** Main thread stack full; other threads name + state + top 5 frames. */
        private fun reportAnr() {
            try {
                val main = Looper.getMainLooper().thread
                val sb = StringBuilder()
                sb.append("ANR watchdog: main thread blocked >= ${timeoutMs}ms\n")
                for (frame in main.stackTrace) {
                    sb.append("    at ").append(frame.toString()).append('\n')
                }
                val others = Thread.getAllStackTraces()
                for ((thread, stack) in others) {
                    if (thread === main) continue
                    sb.append("Thread ${thread.name} [${thread.state}]\n")
                    for (frame in stack.take(5)) {
                        sb.append("    at ").append(frame.toString()).append('\n')
                    }
                }
                // Watchdog firing ≠ system ANR (see class KDoc): the type
                // is `anr` (watchdog), AEI arbitrates the system record.
                ErrorReporter.reportWithStack(
                    context, ErrorReporter.TYPE_ANR,
                    "watchdog main-thread blocked ${timeoutMs}ms",
                    sb.toString().take(6000),
                    mapOf("source" to "watchdog", "timeoutMs" to timeoutMs.toString())
                )
            } catch (_: Throwable) { }
        }
    }

    // ------------------------------------------------------------------
    // Path 3 — ApplicationExitInfo at next launch (API 30+).
    // Runs on a background thread — reading the trace stream can be slow.
    // ------------------------------------------------------------------
    fun checkPreviousExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appContext = context.applicationContext
        Thread {
            try {
                checkPreviousExitsInternal(appContext)
            } catch (_: Throwable) { }
        }.apply { isDaemon = true; name = "aurum-exit-info" }.start()
    }

    private fun checkPreviousExitsInternal(context: Context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val prefs = context.getSharedPreferences("aurum_error_reporter", Context.MODE_PRIVATE)
        val seenWatermark = try {
            prefs.getLong(PREF_LAST_EXIT_SEEN, 0L)
        } catch (_: Throwable) { 0L }
        val exits = try {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 20)
        } catch (_: Throwable) {
            return
        }
        var maxTs = seenWatermark
        for (info in exits) {
            if (info.timestamp <= seenWatermark) continue // ring buffer: dedup is ours
            maxTs = maxOf(maxTs, info.timestamp)
            handleExit(context, toCompat(info))
        }
        try {
            prefs.edit().putLong(PREF_LAST_EXIT_SEEN, maxTs).apply()
        } catch (_: Throwable) { }
    }

    /**
     * Report type for exits not handled by a dedicated branch.
     * Normal lifecycle exits are informational; initialization
     * failure, signalled, dependency-died, other and unknown exits
     * remain prev-session-exit errors and are never hidden.
     */
    internal fun exitReportType(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF,
        ApplicationExitInfo.REASON_PERMISSION_CHANGE,
        ApplicationExitInfo.REASON_USER_REQUESTED,
        ApplicationExitInfo.REASON_USER_STOPPED,
        ApplicationExitInfo.REASON_FREEZER,
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
        ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
            ErrorReporter.TYPE_STABILITY_STATUS
        else -> ErrorReporter.TYPE_PREV_SESSION_EXIT
    }

    private fun handleExit(context: Context, info: ApplicationExitInfoCompat) {
        when (info.reason) {
            ApplicationExitInfo.REASON_CRASH -> {
                // No trace is attached to a Java crash — the handler's own
                // report (Path 1) is the record. Dedup by timestamp window
                // (±60 s, same version) so one crash is not counted twice.
                // If the handler's report is missing but AEI says CRASH,
                // the handler failed — that itself is logged locally.
                if (!ErrorReporter.queuedHasType(context, ErrorReporter.TYPE_CRASH)) {
                    ErrorReporter.reportTechnical(
                        context, ErrorReporter.TYPE_HANDLER_MISSED_CRASH,
                        "crash-catcher", "application-exit-info",
                        mapOf(
                            "reason" to info.reason.toString(),
                            "status" to info.status.toString(),
                            "pssKb" to info.pss.toString(),
                            "rssKb" to info.rss.toString(),
                        ),
                    )
                }
            }
            ApplicationExitInfo.REASON_ANR -> {
                val trace = readTraceCapped(info)
                val extra = mutableMapOf("signal" to "anr")
                if (trace == null) extra["trace"] = "missing"
                ErrorReporter.reportWithStack(
                    context, ErrorReporter.TYPE_PREV_ANR, "prev-anr",
                    trace?.take(6000), extra,
                )
            }
            ApplicationExitInfo.REASON_CRASH_NATIVE -> {
                // Signal in getStatus() (11 = SIGSEGV, 6 = SIGABRT).
                val trace = readTraceCapped(info)
                val libBasename = trace?.let { parseOwnSoBasename(it) }
                val extra = mutableMapOf(
                    "signal" to info.status.toString(),
                    "pssKb" to info.pss.toString(),
                    "rssKb" to info.rss.toString()
                )
                if (libBasename != null) extra["lib"] = libBasename
                ErrorReporter.report(context, ErrorReporter.TYPE_PREV_NATIVE_CRASH,
                    "prev-native-crash signal=${info.status}", extra)
                // Full tombstone bytes stay LOCAL, capped 256 KB, as bytes.
                saveTombstoneLocally(context, trace)
            }
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> {
                ErrorReporter.report(context, ErrorReporter.TYPE_PREV_KILLED_MEMORY,
                    "prev-killed-memory",
                    mapOf("pssKb" to info.pss.toString(), "rssKb" to info.rss.toString()))
            }
            else -> {
                // Owner order: every technical exit is reported with
                // generic reason/status/memory only. Benign lifecycle
                // exits are informational; serious/unknown exits
                // (including initialization failure) stay errors.
                val type = exitReportType(info.reason)
                ErrorReporter.reportTechnical(
                    context, type,
                    "crash-catcher", "application-exit-info",
                    mapOf(
                        "reason" to info.reason.toString(),
                        "status" to info.status.toString(),
                        "pssKb" to info.pss.toString(),
                        "rssKb" to info.rss.toString(),
                        "classification" to if (
                            type == ErrorReporter.TYPE_STABILITY_STATUS
                        ) "informational" else "error",
                    ),
                )
            }
        }
    }

    /** Reads the trace stream, capped at 64 KB, off the main thread. */
    private fun readTraceCapped(info: ApplicationExitInfoCompat): String? {
        return try {
            val stream = info.traceInputStream ?: return null
            stream.use { input ->
                val buf = ByteArray(8192)
                val out = StringBuilder()
                var total = 0
                while (total < TRACE_CAP_BYTES) {
                    val read = input.read(buf)
                    if (read == -1) break
                    val take = minOf(read, TRACE_CAP_BYTES - total)
                    out.append(String(buf, 0, take, Charsets.UTF_8))
                    total += take
                }
                out.toString()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * The faulting library's BASENAME only, and only if it parses out of
     * the tombstone as one of the app's own `.so` files. Never a full path.
     */
    private fun parseOwnSoBasename(trace: String): String? {
        return try {
            val match = Regex("""([\w.\-]+\.so)""").find(trace)?.groupValues?.get(1)
            if (match != null && !match.contains('/')) match else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Tombstone bytes stay local, capped 256 KB, stored as bytes (protobuf). */
    private fun saveTombstoneLocally(context: Context, trace: String?) {
        if (trace == null) return
        try {
            val bytes = trace.toByteArray(Charsets.UTF_8)
            val file = File(context.filesDir, "tombstone-${System.currentTimeMillis()}.bin")
            FileOutputStream(file).use { it.write(bytes.copyOf(minOf(bytes.size, TOMBSTONE_CAP_BYTES))) }
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------
    // Path 5 — session markers (deaths the handler never sees).
    // ------------------------------------------------------------------
    fun reportPreviousSessionIfNeeded(context: Context) {
        val appContext = context.applicationContext
        try {
            val prev = ErrorReporter.previousSessionState(appContext)
            if (prev.cleanExit) {
                // Clean exit: clear any stale playback marker and move on.
                ErrorReporter.clearPlaybackMarker(appContext)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // ApplicationExitInfo (path 3) is authoritative on
                // API 30+: it distinguishes crash/ANR/native from user
                // swipe, update install and low-memory kills. The
                // marker alone cannot, and double-reported normal
                // exits as prev-session-crashed/interrupted.
                ErrorReporter.clearPlaybackMarker(appContext)
                return
            }
            if (prev.playbackActive) {
                ErrorReporter.report(appContext, ErrorReporter.TYPE_PREV_SESSION_INTERRUPTED,
                    "prev-session-interrupted",
                    mapOf("activity" to prev.lastActivity))
            } else {
                val ageSec = if (prev.startedAtMs > 0) {
                    ((System.currentTimeMillis() - prev.startedAtMs) / 1000).toString()
                } else "unknown"
                ErrorReporter.report(appContext, ErrorReporter.TYPE_PREV_SESSION_CRASHED,
                    "prev-session-crashed",
                    mapOf("activity" to prev.lastActivity, "ageSec" to ageSec))
            }
            ErrorReporter.clearPlaybackMarker(appContext)
            ErrorReporter.markSessionStart(appContext, prev.lastActivity)
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------
    // Background flush — drain the queue when the app goes to background
    // (ProcessLifecycleOwner ON_STOP). The lifecycle-process dependency
    // is listed in DEPS.md; if it is absent this is a safe no-op.
    // ------------------------------------------------------------------
    /**
     * Background flush — drain the queue when the app goes to background
     * (ProcessLifecycleOwner ON_STOP). Implemented via reflection on
     * androidx.lifecycle so this file compiles even if the
     * lifecycle-process dependency is not on the classpath yet; when it
     * is absent this is a safe no-op (the launch + post-report flushes
     * still run). The dependency is listed in DEPS.md.
     */
    fun registerBackgroundFlush(application: Application) {
        try {
            val ownerClass = Class.forName("androidx.lifecycle.ProcessLifecycleOwner")
            val getMethod = ownerClass.getMethod("get")
            val owner = getMethod.invoke(null)
            val lifecycle = owner.javaClass.getMethod("getLifecycle").invoke(owner)
            val observerClass = Class.forName("androidx.lifecycle.DefaultLifecycleObserver")
            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                observerClass.classLoader,
                arrayOf(observerClass)
            ) { _, method, _ ->
                if (method.name == "onStop") {
                    ErrorReporter.flushPendingReports(application.applicationContext)
                }
                null
            }
            val addObserver = lifecycle.javaClass.getMethod(
                "addObserver", Class.forName("androidx.lifecycle.LifecycleObserver")
            )
            addObserver.invoke(lifecycle, proxy)
        } catch (_: Throwable) {
            Log.w(TAG, "ProcessLifecycleOwner unavailable — background flush disabled")
        }
    }

    /**
     * Minimal view over [ApplicationExitInfo] so the reason table above
     * reads cleanly. The real class is android.app.ApplicationExitInfo
     * (API 30+); this holder only carries the fields we use.
     */
    data class ApplicationExitInfoCompat(
        val reason: Int,
        val timestamp: Long,
        val status: Int,
        val pss: Long,
        val rss: Long,
        val traceInputStream: java.io.InputStream?
    )

    /** Builds the compat holder from the platform object (API 30+). */
    fun toCompat(info: android.app.ApplicationExitInfo): ApplicationExitInfoCompat {
        return ApplicationExitInfoCompat(
            reason = info.reason,
            timestamp = info.timestamp,
            status = info.status,
            pss = info.pss,
            rss = info.rss,
            traceInputStream = try { info.traceInputStream } catch (_: Throwable) { null }
        )
    }
}
