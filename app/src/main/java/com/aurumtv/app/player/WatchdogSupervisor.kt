package com.aurumtv.app.player

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import com.aurumtv.app.report.ErrorReporter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Registry and trip counters for the runtime watchdogs W1..W6.
 *
 * - W1 progress/freeze (StallDetector FROZEN)
 * - W2 black-frame: registered but deliberately NOT armed (P-042 spec
 *   conflict — no pixel access on any engine path). [record] is a no-op
 *   for W2, so its counter stays 0.
 * - W3 wedged buffering (StallDetector BUFFERING_WEDGED)
 * - W4 prepare/first-frame timeout
 * - W5 supervisor/coordinator ladder (engine switch / L3 failover)
 * - W6 thermal/memory (ComponentCallbacks2 trim + thermal status)
 *
 * Counters are process-lifetime trip counts only. Privacy: reports carry
 * generic counts and levels only — never URLs, titles, or names.
 */
object WatchdogSupervisor {

    const val W1: String = "W1"
    const val W2: String = "W2"
    const val W3: String = "W3"
    const val W4: String = "W4"
    const val W5: String = "W5"
    const val W6: String = "W6"

    data class WatchdogInfo(val id: String, val name: String, val armed: Boolean)

    private val registryList: List<WatchdogInfo> = listOf(
        WatchdogInfo(W1, "progress/freeze", armed = true),
        // P-042: deliberately not armed; counter stays 0.
        WatchdogInfo(W2, "black-frame", armed = false),
        WatchdogInfo(W3, "wedged buffering", armed = true),
        WatchdogInfo(W4, "prepare/first-frame", armed = true),
        WatchdogInfo(W5, "supervisor/coordinator ladder", armed = true),
        WatchdogInfo(W6, "thermal/memory", armed = true),
    )

    /**
     * Trip counters per watchdog id (W1..W6), pre-populated at 0.
     * Public field so diagnostics/self-test can read it via reflection.
     */
    @JvmField
    val counters: Map<String, AtomicLong> = linkedMapOf(
        W1 to AtomicLong(0L),
        W2 to AtomicLong(0L),
        W3 to AtomicLong(0L),
        W4 to AtomicLong(0L),
        W5 to AtomicLong(0L),
        W6 to AtomicLong(0L),
    )

    fun registeredIds(): Collection<String> = counters.keys.toList()

    fun registry(): List<WatchdogInfo> = registryList

    fun isArmed(id: String): Boolean =
        registryList.firstOrNull { it.id == id }?.armed == true

    /** Count one trip of watchdog [id]. Unknown or unarmed (W2) ids are ignored. */
    fun record(id: String) {
        if (!isArmed(id)) return
        counters[id]?.incrementAndGet()
    }

    fun snapshot(): Map<String, Long> = counters.mapValues { it.value.get() }

    /**
     * Only foreground critical pressure is reportable. UI_HIDDEN and
     * BACKGROUND (the only levels delivered since Android 14) are
     * normal lifecycle signals, never playback errors.
     */
    internal fun isReportableTrimLevel(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL

    // ---- W6 wiring (thermal/memory) ----

    private val initialized = AtomicBoolean(false)
    private var componentCallbacks: ComponentCallbacks2? = null

    // Typed as Any: PowerManager.OnThermalStatusChangedListener only
    // exists on API 29+, so the field type must not reference it.
    private var thermalListener: Any? = null

    /** Idempotent. Registers the W6 memory/thermal listeners once per process. */
    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        try {
            val callbacks = object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    // onTrimMemory is a lifecycle/pressure signal,
                    // not an error: UI_HIDDEN/BACKGROUND are normal
                    // (field reports 2026-12-02). There are no app
                    // bitmap/catalog caches to trim; never touch the
                    // active player. Only foreground critical pressure
                    // is reportable W6 evidence.
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                        record(W6)
                    }
                    if (!isReportableTrimLevel(level)) return
                    record(W6)
                    reportCounts(appContext, "watchdog-trim-memory", level)
                }

                override fun onLowMemory() {
                    record(W6)
                    reportCounts(appContext, "watchdog-low-memory", -1)
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit
            }
            componentCallbacks = callbacks
            appContext.registerComponentCallbacks(callbacks)
        } catch (_: Throwable) {
            // Watchdog wiring must never break playback.
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val powerManager = appContext.getSystemService(PowerManager::class.java)
                if (powerManager != null) {
                    val listener = PowerManager.OnThermalStatusChangedListener { status ->
                        if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                            record(W6)
                        }
                    }
                    thermalListener = listener
                    powerManager.addThermalStatusListener(appContext.mainExecutor, listener)
                }
            } catch (_: Throwable) {
                // Thermal listener is best-effort (not on every device).
            }
        }
    }

    private fun reportCounts(context: Context, operation: String, level: Int) {
        try {
            val extra = LinkedHashMap<String, String>()
            snapshot().forEach { (id, count) -> extra[id.lowercase()] = count.toString() }
            if (level >= 0) extra["trimLevel"] = level.toString()
            ErrorReporter.reportTechnical(
                context, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "playback", operation, extra,
            )
        } catch (_: Throwable) {
            // Reporting must never break playback.
        }
    }
}
