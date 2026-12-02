package com.aurumtv.app.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter

/**
 * UI fault monitor (self-test `ui-monitor`): on every screen resume,
 * verifies the sidebar (when the screen has one) and the screen's key
 * buttons exist and are visible, records faults, and reports them
 * generically (screen class + fault kind only — no user data).
 * [lastFaults] is null until at least one screen was verified, so the
 * self-test SKIPs instead of fake-passing.
 */
object UiMonitor {

    private val dedup = UiAnomalyDedup()
    @Volatile private var lastScreen: String? = null
    @Volatile private var pendingBackFrom: java.lang.ref.WeakReference<Activity>? = null
    @Volatile private var pendingBackAtMs: Long = 0L
    private val installed = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Activity, Boolean>(),
    )

    /** Generic control ID only: resource entry name or class name. */
    private fun controlId(activity: Activity, view: View?): String {
        if (view == null) return "none"
        if (view.id != View.NO_ID) {
            runCatching {
                return activity.resources.getResourceEntryName(view.id)
            }
        }
        return view.javaClass.simpleName
    }

    private fun report(
        activity: Activity,
        anomaly: UiMovementMonitor.Anomaly?,
        control: View?,
    ) {
        if (anomaly == null) return
        val screen = activity.javaClass.simpleName
        val controlId = controlId(activity, control)
        val now = System.currentTimeMillis()
        val fingerprint = listOf(
            screen, anomaly.area, anomaly.operation, anomaly.action,
            anomaly.expected, anomaly.actual, controlId,
        ).joinToString("|")
        if (!dedup.shouldReport(fingerprint, now)) return
        ErrorReporter.reportUiMovement(
            activity, screen, anomaly.area, anomaly.operation,
            anomaly.action, anomaly.expected, anomaly.actual,
            controlId, now,
        )
    }

    private fun focusActual(view: View?): String = when {
        view == null -> "no-focus"
        !view.isShown || view.visibility != View.VISIBLE -> "focus-hidden"
        !view.isEnabled -> "focus-disabled"
        !view.isFocusable -> "focus-not-focusable"
        else -> "focus-valid"
    }

    /**
     * Global focus monitor (owner rule 2026-12-02): any focus landing
     * on a hidden/disabled/non-focusable control, or focus lost on a
     * key screen, is reported immediately with time/screen/control.
     */
    fun install(activity: Activity) {
        synchronized(installed) {
            if (!installed.add(activity)) return
        }
        val decor = activity.window?.decorView ?: return
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            if (activity.isFinishing || activity.isDestroyed) {
                return@addOnGlobalFocusChangeListener
            }
            val actual = focusActual(newFocus)
            if (actual != "focus-valid") {
                report(
                    activity,
                    UiMovementMonitor.focus("focus-change", "focus-valid", actual),
                    newFocus,
                )
            }
        }
    }

    /** BACK pressed: next resume must be an allowed return. */
    fun onBackPressed(activity: Activity) {
        pendingBackFrom = java.lang.ref.WeakReference(activity)
        pendingBackAtMs = System.currentTimeMillis()
    }

    /**
     * Transition/back-stack monitor (owner rule 2026-12-02):
     * expected-vs-actual against prototype v49 + navigation plan.
     * Generic screen IDs + time only.
     */
    fun onResumed(activity: Activity) {
        val to = activity.javaClass.simpleName
        val backActivity = pendingBackFrom?.get()
        val backFrom = backActivity?.javaClass?.simpleName
        // BACK that only closed a layer leaves its activity resumed;
        // it must not poison the next unrelated transition.
        if (UiMovementMonitor.backExpectationValid(
                backFrom,
                backActivity?.isFinishing == true,
                System.currentTimeMillis() - pendingBackAtMs,
            )
        ) {
            pendingBackFrom = null
            if (backFrom != null && !UiMovementMonitor.isBackReturnAllowed(backFrom, to)) {
                report(
                    activity,
                    UiMovementMonitor.navigation(
                        "back-return", "allowed-return-from-$backFrom", to,
                    ),
                    null,
                )
            }
        } else {
            pendingBackFrom = null
            if (!UiMovementMonitor.isTransitionAllowed(lastScreen, to)) {
                report(
                    activity,
                    UiMovementMonitor.navigation(
                        "transition",
                        "allowed-transition-from-${lastScreen ?: "none"}", to,
                    ),
                    null,
                )
            }
        }
        lastScreen = to
    }

    /** Remote/key navigation + click validity monitor. */
    fun onKey(activity: Activity, event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        val focused = activity.currentFocus
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val actual = when {
                    focused == null -> "click-no-focus"
                    !focused.isEnabled -> "click-disabled"
                    !focused.isShown -> "click-hidden"
                    else -> "click-valid"
                }
                report(
                    activity,
                    UiMovementMonitor.click("remote-ok", "click-valid", actual),
                    focused,
                )
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val decor = activity.window?.decorView ?: return
                decor.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    val actual = focusActual(activity.currentFocus)
                    if (actual != "focus-valid") {
                        report(
                            activity,
                            UiMovementMonitor.focus(
                                "dpad-move", "focus-valid", actual,
                            ),
                            activity.currentFocus,
                        )
                    }
                }
            }
        }
    }

    /** Touch click validity monitor; hit-tests clickable controls. */
    fun onTouch(activity: Activity, event: MotionEvent) {
        if (event.action != MotionEvent.ACTION_UP) return
        val decor = activity.window?.decorView ?: return
        val hit = hitClickable(decor, event.rawX.toInt(), event.rawY.toInt())
            ?: return
        val actual = when {
            !hit.isEnabled -> "click-disabled"
            !hit.isShown -> "click-hidden"
            else -> "click-valid"
        }
        report(
            activity,
            UiMovementMonitor.click("touch", "click-valid", actual),
            hit,
        )
    }

    private fun hitClickable(view: View, x: Int, y: Int): View? {
        if (!view.isShown) return null
        val location = IntArray(2).also { view.getLocationOnScreen(it) }
        if (x !in location[0] until location[0] + view.width ||
            y !in location[1] until location[1] + view.height
        ) return null
        if (view is ViewGroup) {
            for (index in view.childCount - 1 downTo 0) {
                hitClickable(view.getChildAt(index), x, y)?.let { return it }
            }
        }
        return if (view.isClickable) view else null
    }

    @Volatile
    private var faults: List<String>? = null

    @Volatile
    private var verifiedScreens: Int = 0

    fun lastFaults(): List<String>? = faults

    fun verifiedCount(): Int = verifiedScreens

    /** Key views per screen class (generic ids only). */
    private val keyViews: Map<String, List<Int>> = mapOf(
        "LiveTvActivity" to listOf(R.id.sidebar, R.id.rvPackages, R.id.rvChannels),
        "MoviesActivity" to listOf(R.id.sidebar, R.id.rvPackages, R.id.rvItems),
        "SeriesActivity" to listOf(R.id.sidebar, R.id.rvPackages, R.id.rvItems),
        "FavoritesActivity" to listOf(R.id.sidebar, R.id.rvFavChannels),
        "ProfileActivity" to listOf(R.id.sidebar, R.id.rvProfiles),
        "SearchActivity" to listOf(R.id.sidebar, R.id.searchField),
        "SettingsActivity" to listOf(R.id.sidebar, R.id.settingsContainer),
        "DetailActivity" to listOf(R.id.btnWatch),
        "PlayerActivity" to listOf(R.id.playerSurface, R.id.btnPlayPause),
        "AddListActivity" to listOf(R.id.fieldUrl, R.id.fieldName),
    )

    fun verify(activity: Activity) {
        install(activity)
        val screen = activity.javaClass.simpleName
        val ids = keyViews[screen] ?: return
        // Post: views must be laid out before visibility is meaningful.
        activity.window?.decorView?.post {
            val found = mutableListOf<String>()
            for (id in ids) {
                val view = activity.findViewById<View>(id)
                val actual = when {
                    view == null -> "missing"
                    view.visibility == View.GONE -> "gone"
                    view.visibility != View.VISIBLE -> "not-visible"
                    !view.isEnabled -> "disabled"
                    view.isClickable && !view.isFocusable -> "not-focusable"
                    else -> "visible-enabled"
                }
                if (actual != "visible-enabled") {
                    found += "$screen:$actual-view"
                    val anomaly = UiMovementMonitor.button(
                        action = "screen-entry",
                        expected = "visible-enabled",
                        actual = actual,
                    )
                    if (anomaly != null) {
                        ErrorReporter.reportUiMovement(
                            activity, screen, anomaly.area, anomaly.operation,
                            anomaly.action, anomaly.expected, anomaly.actual,
                        )
                    }
                }
            }
            val orientation = activity.resources.configuration.orientation
            if (orientation != Configuration.ORIENTATION_LANDSCAPE) {
                found += "$screen:not-landscape"
                val anomaly = UiMovementMonitor.screen(
                    action = "orientation",
                    expected = "landscape",
                    actual = orientation.toString(),
                )
                if (anomaly != null) {
                    ErrorReporter.reportUiMovement(
                        activity, screen, anomaly.area, anomaly.operation,
                        anomaly.action, anomaly.expected, anomaly.actual,
                    )
                }
            }
            val decor = activity.window?.decorView
            if (decor != null && decor.width > 0 && decor.height > decor.width) {
                found += "$screen:portrait-window"
                val anomaly = UiMovementMonitor.screen(
                    action = "window-shape",
                    expected = "landscape-window",
                    actual = "portrait-window",
                )
                if (anomaly != null) {
                    ErrorReporter.reportUiMovement(
                        activity, screen, anomaly.area, anomaly.operation,
                        anomaly.action, anomaly.expected, anomaly.actual,
                    )
                }
            }
            // Fullscreen is re-applied on resume; give WindowInsets one
            // settle interval so transient bars are not false anomalies.
            decor?.postDelayed({
                val barsVisible = androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                if (barsVisible == true && !activity.isFinishing) {
                    val anomaly = UiMovementMonitor.screen(
                        action = "fullscreen",
                        expected = "system-bars-hidden",
                        actual = "system-bars-visible",
                    )
                    if (anomaly != null) {
                        ErrorReporter.reportUiMovement(
                            activity, screen, anomaly.area, anomaly.operation,
                            anomaly.action, anomaly.expected, anomaly.actual,
                        )
                    }
                }
            }, 750L)
            // Focus must exist and be valid on key screens once laid out.
            decor?.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val actual = focusActual(activity.currentFocus)
                    if (actual != "focus-valid") {
                        report(
                            activity,
                            UiMovementMonitor.focus(
                                "screen-entry", "focus-valid", actual,
                            ),
                            activity.currentFocus,
                        )
                    }
                }
            }, 800L)
            verifiedScreens++
            faults = found
            if (found.isNotEmpty()) {
                ErrorReporter.reportTechnical(
                    activity, ErrorReporter.TYPE_UI_ERROR, "ui", "ui-monitor-fault",
                    mapOf(
                        "screen" to screen,
                        "faultCount" to found.size.toString(),
                        "featureId" to "touch",
                        "eventTimeMs" to System.currentTimeMillis().toString(),
                    ),
                )
            }
        }
    }
}
