package com.aurumtv.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.aurumtv.app.report.CrashCatcher
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.selftest.SelfTestRunner
import com.aurumtv.app.settings.KidsLock
import com.aurumtv.app.settings.SettingsStore
import com.aurumtv.app.settings.SleepTimer
import com.aurumtv.app.player.DecoderPrewarm
import com.aurumtv.app.update.UpdateChecker
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AppBootstrap — the single ordered entry point for everything that must
 * run at application start. The scaffold's Application class calls
 * `AppBootstrap.init(this)` as the FIRST thing in `onCreate`.
 *
 * Order is the contract (`aurum-self-test` §3, `continuous-crash-catcher`
 * §2 — any code that runs before the catcher is unprotected):
 *
 * 1. [ErrorReporter.installCrashHandler] — FIRST. The uncaught-exception
 *    handler (chained, OOM-safe, disk-only, fsync queue).
 * 2. [CrashCatcher.startAnrWatchdog] — the main-thread ANR watchdog.
 * 3. [CrashCatcher.checkPreviousExits] — ApplicationExitInfo, background.
 * 4. [CrashCatcher.reportPreviousSessionIfNeeded] — session markers.
 * 5. [ErrorReporter.flushPendingReports] — drain the queue from last run.
 * 6. [CrashCatcher.registerBackgroundFlush] — ON_STOP drain.
 * 7. [SelfTestRunner.runAsync] — the automatic boot self-test (decision
 *    48): runs by itself, on Dispatchers.IO, concurrently with the
 *    splash (~2.2 s), never delays navigation, 10 s budget. A red
 *    result is a local log line + a scrubbed report + a line on the
 *    self-test row in Settings. Never a dialog, never a blocked launch.
 * 8. [SleepTimer.rearmAfterRestart] — re-registers the sleep-timer alarm
 *    backstop from the persisted deadline (a reboot must not silently
 *    cancel the night's timer).
 * 9. [UpdateChecker.checkOnLaunch] — one auto-check 1.5 s after start
 *    (only when Settings #27 is on; silent on failure).
 * 10. [KidsLock.onAppStart] — a new cold start locks again: the unlock
 *     session is per-run only and is cleared here (process death clears
 *     it anyway; this is the explicit reset).
 * 11. [ErrorReporter.markSessionStart] — the session flag (commit()).
 *
 * Field ANR/init-failure fix (2026-12-02): only the crash handler,
 * ANR watchdog, background-flush lifecycle registration and KidsLock
 * reset run on the main thread. Settings/disk/report/self-test/
 * prewarm/sleep/update/session-marker work runs sequentially on one
 * daemon thread, preserving the order above without blocking
 * Application.onCreate or first-frame startup.
 *
 * Everything here is guarded: a failure in any step is logged locally
 * and never crashes the launch.
 */
object AppBootstrap {

    private const val UPDATE_CHECK_DELAY_MS = 1500L

    private val started = AtomicBoolean(false)

    private fun step(context: android.content.Context, name: String, block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                context, ErrorReporter.TYPE_BOOTSTRAP_ERROR,
                "bootstrap", name, throwable,
            )
        }
    }

    fun init(app: Application) {
        if (!started.compareAndSet(false, true)) return
        val context = app.applicationContext
        val initStartedAtMs = SystemClock.elapsedRealtime()
        step(context, "install-crash-handler") { ErrorReporter.installCrashHandler(context) }
        step(context, "anr-watchdog") { CrashCatcher.startAnrWatchdog(context) }
        step(context, "background-flush") { CrashCatcher.registerBackgroundFlush(app) }
        step(context, "kids-lock") { KidsLock.onAppStart() }
        Thread {
            step(context, "reporting-setting") {
                val store = SettingsStore(context)
                ErrorReporter.setReportingEnabled(context, store.errorReportsEnabled)
            }
            step(context, "previous-exits") { CrashCatcher.checkPreviousExits(context) }
            step(context, "previous-session") {
                CrashCatcher.reportPreviousSessionIfNeeded(context)
            }
            // Immediately after the previous-session read (same thread,
            // read-before-write preserved): minimise the window where a
            // death would leave the previous marker in place.
            step(context, "session-marker") {
                ErrorReporter.markSessionStart(context, "startup")
            }
            step(context, "flush-reports") { ErrorReporter.flushPendingReports(context) }
            step(context, "self-test") { SelfTestRunner.runAsync(context) }
            step(context, "decoder-prewarm") { DecoderPrewarm.start() }
            step(context, "sleep-timer") { SleepTimer.rearmAfterRestart(context) }
            step(context, "update-check") {
                if (SettingsStore(context).checkUpdatesAtStartup) {
                    val elapsedMs = SystemClock.elapsedRealtime() - initStartedAtMs
                    val delayMs = (UPDATE_CHECK_DELAY_MS - elapsedMs).coerceAtLeast(0L)
                    Handler(Looper.getMainLooper()).postDelayed(
                        { UpdateChecker.checkOnLaunch(context) },
                        delayMs
                    )
                }
            }
        }.apply {
            isDaemon = true
            name = "aurum-bootstrap"
            start()
        }
    }
}
