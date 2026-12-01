package com.aurumtv.app.settings

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * SleepTimer — stop playback after a chosen duration (setting #14).
 *
 * Authority: `sleep-timer` (§1–§7) + plan decision 42.
 * Presets (setting #14): Off / 30 / 60 / 90 / 120 min. The last-used
 * duration is remembered.
 *
 * The model — a DEADLINE, not a countdown: the deadline is
 * `SystemClock.elapsedRealtime() + duration` (wall clock moves; elapsed
 * realtime does not). It is persisted the moment it is set and cleared
 * the moment it fires or is cancelled. On service start the deadline is
 * read back: if it passed while dead → fire immediately (fade skipped);
 * if it is in the future → resume the countdown.
 *
 * End of timer — decision 42: when the time ends, the app waits until
 * the end of the current episode and then stops (never cuts mid-episode).
 * "End of episode" is only definable for VOD items with a known duration
 * (series episodes, films); for live TV the timer stops at the set time.
 * [resolveStopAtElapsedMs] computes the exact stop moment; the playback
 * service delays until then, fades out on [AudioFxManager]'s own gain
 * line, waits a short tail so buffered audio drains, then pauses —
 * pause, not stop-and-release (the position is kept; the user resumes
 * in the morning from exactly where they fell asleep).
 *
 * Primitives: the primary is a coroutine delay in the playback service
 * (exact, cheap, cancellable); the backstop is AlarmManager
 * `setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, …)` registered
 * when the timer is set — it survives process death and Doze. If exact
 * alarms are denied (API 31+), the backstop degrades to
 * `setAndAllowWhileIdle` (inexact) and the UI says so. WorkManager is
 * never the primary (inexact, 15-min minimum). The service owns the
 * timer; the UI only sets, cancels, and displays.
 *
 * Wiring (playback-service agent): the service reads
 * [SleepTimer.deadlineElapsedMs] on start, delays until
 * [resolveStopAtElapsedMs] for the current item, calls
 * [AudioFxManager.fadeOutForSleep], pauses, and restores the fade gain
 * in `finally`. [SleepTimerAlarmReceiver] tells the service to stop when
 * the backstop fires. [BootReceiver] re-registers the alarm after reboot.
 * Manifest entries are listed in DEPS.md.
 */
object SleepTimer {

    private const val TAG = "AurumSleepTimer"
    private const val PREFS = "aurum_sleep_timer"
    private const val KEY_DEADLINE_ELAPSED_MS = "deadline_elapsed_ms"
    private const val KEY_DURATION_MIN = "duration_min"
    private const val KEY_LAST_DURATION_MIN = "last_duration_min"

    const val ACTION_TIMER_FIRED = "com.aurumtv.app.SLEEP_TIMER_FIRED"
    const val ACTION_TIMER_STOP = "com.aurumtv.app.SLEEP_TIMER_STOP"

    /** Fade duration before stopping (noise-timer's 20 s default). */
    const val FADE_MS = 20_000L

    /** Buffered-audio tail that must drain after the ramp hits zero. */
    const val TAIL_MS = 500L

    private const val REQUEST_CODE_ALARM = 0x5EED

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The persisted deadline in elapsed-realtime ms, or 0 when no timer is armed. */
    fun deadlineElapsedMs(context: Context): Long =
        try { prefs(context).getLong(KEY_DEADLINE_ELAPSED_MS, 0L) } catch (_: Throwable) { 0L }

    fun isArmed(context: Context): Boolean = deadlineElapsedMs(context) > 0L

    /** Remaining time in ms (0 when the deadline passed or no timer). */
    fun remainingMs(context: Context, nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long =
        (deadlineElapsedMs(context) - nowElapsedMs).coerceAtLeast(0L)

    fun lastDurationMinutes(context: Context): Int =
        try { prefs(context).getInt(KEY_LAST_DURATION_MIN, 30) } catch (_: Throwable) { 30 }

    /**
     * Arms the timer for [minutes] (0 = off/cancel). Called from the
     * setting (#14) via [SettingsStore.applySideEffect] and from the
     * player sheet. One timer at a time: setting a new one replaces the
     * old atomically.
     */
    fun applyPreset(context: Context, presetValue: String) {
        val minutes = presetValue.toIntOrNull() ?: 0
        if (minutes <= 0) {
            cancel(context)
        } else {
            arm(context, minutes)
        }
    }

    fun arm(context: Context, minutes: Int) {
        val appContext = context.applicationContext
        val deadline = SystemClock.elapsedRealtime() + minutes * 60_000L
        try {
            prefs(appContext).edit()
                .putLong(KEY_DEADLINE_ELAPSED_MS, deadline)
                .putInt(KEY_DURATION_MIN, minutes)
                .putInt(KEY_LAST_DURATION_MIN, minutes)
                .apply()
        } catch (_: Throwable) { }
        registerAlarmBackstop(appContext, deadline)
    }

    /** Extends the deadline by [extraMinutes] (player / notification "+15 min"). */
    fun extend(context: Context, extraMinutes: Int) {
        val appContext = context.applicationContext
        val current = deadlineElapsedMs(appContext)
        if (current <= 0L) return
        val deadline = current + extraMinutes * 60_000L
        try {
            prefs(appContext).edit().putLong(KEY_DEADLINE_ELAPSED_MS, deadline).apply()
        } catch (_: Throwable) { }
        registerAlarmBackstop(appContext, deadline)
    }

    fun cancel(context: Context) {
        val appContext = context.applicationContext
        try {
            prefs(appContext).edit()
                .putLong(KEY_DEADLINE_ELAPSED_MS, 0L)
                .putInt(KEY_DURATION_MIN, 0)
                .apply()
        } catch (_: Throwable) { }
        cancelAlarmBackstop(appContext)
    }

    /**
     * Decision 42 — the exact stop moment in elapsed-realtime ms.
     * VOD with a known duration: wait until the episode ends, then stop
     * (never cut mid-episode). Live TV (or unknown duration): stop at
     * the deadline. If the episode already ends before the deadline,
     * the deadline itself is the stop moment.
     *
     * Pure logic — unit-testable (see `sleep-timer` check in SelfTest).
     */
    fun resolveStopAtElapsedMs(
        deadlineElapsedMs: Long,
        isLive: Boolean,
        durationMs: Long,
        positionMs: Long,
        nowElapsedMs: Long
    ): Long {
        if (isLive || durationMs <= 0L) return deadlineElapsedMs
        val remainingInEpisodeMs = (durationMs - positionMs).coerceAtLeast(0L)
        val episodeEndElapsedMs = nowElapsedMs + remainingInEpisodeMs
        return maxOf(deadlineElapsedMs, episodeEndElapsedMs)
    }

    /** True when the stop should wait for the episode end (VOD, known duration). */
    fun waitsForEpisodeEnd(isLive: Boolean, durationMs: Long): Boolean =
        !isLive && durationMs > 0L

    // ------------------------------------------------------------------
    // AlarmManager backstop — survives process death and Doze.
    // ------------------------------------------------------------------
    private fun alarmIntent(context: Context): PendingIntent {
        val intent = Intent(context, SleepTimerAlarmReceiver::class.java)
            .setAction(ACTION_TIMER_FIRED)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, REQUEST_CODE_ALARM, intent, flags)
    }

    private fun registerAlarmBackstop(context: Context, deadlineElapsedMs: Long) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pending = alarmIntent(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                // Degrade gracefully: inexact backstop, and the UI says so
                // ("Minuteur approximatif"). Never crash, never pretend exactness.
                Log.w(TAG, "Exact alarms denied — sleep timer backstop is approximate")
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadlineElapsedMs, pending)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadlineElapsedMs, pending)
            }
        } catch (_: Throwable) { }
    }

    private fun cancelAlarmBackstop(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(alarmIntent(context))
        } catch (_: Throwable) { }
    }

    /** Re-registers the alarm from the persisted deadline (boot / app restart). */
    fun rearmAfterRestart(context: Context) {
        val appContext = context.applicationContext
        val deadline = deadlineElapsedMs(appContext)
        if (deadline <= 0L) return
        if (deadline <= SystemClock.elapsedRealtime()) {
            // Deadline passed while dead → fire immediately (fade skipped,
            // the user is asleep — don't play a fade to nobody). The
            // service observes the stale deadline on start and stops.
            return
        }
        registerAlarmBackstop(appContext, deadline)
    }

    // ------------------------------------------------------------------
    // Receivers (manifest entries in DEPS.md).
    // ------------------------------------------------------------------
    /** Alarm backstop: tells the playback service to stop now. */
    class SleepTimerAlarmReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_TIMER_FIRED) return
            try {
                // The service owns the stop (fade → pause → restore gain).
                // A broadcast the service observes; no playback logic here.
                val stop = Intent(ACTION_TIMER_STOP).setPackage(context.packageName)
                context.sendBroadcast(stop)
            } catch (_: Throwable) { }
        }
    }

    /** A reboot must not silently cancel the night's timer. */
    class BootReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
            try {
                rearmAfterRestart(context)
            } catch (_: Throwable) { }
        }
    }
}
