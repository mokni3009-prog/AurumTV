package com.aurumtv.app.ui

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter

/**
 * UI fault monitor (self-test `ui-monitor`): on every screen resume,
 * verifies the sidebar (when the screen has one) and the screen's key
 * buttons exist and are visible, records faults, and reports them
 * generically (screen class + fault kind only — no user data).
 * [lastFaults] is null until at least one screen was verified, so the
 * self-test SKIPs instead of fake-passing.
 *
 * Orientation/window/focus faults follow [UiMonitorPolicy]: checked
 * after a settle interval and confirmed once more before reporting,
 * only while resumed with window focus, one deduped report per root
 * (no duplicate summary). Focus loss first attempts recovery to a
 * valid key control; only a failed recovery is reported. A real
 * persistent portrait window or focus loss still reports.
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

    private fun isResumed(activity: Activity): Boolean =
        (activity as? LifecycleOwner)?.lifecycle?.currentState
            ?.isAtLeast(Lifecycle.State.RESUMED) ?: true

    private fun windowFocused(activity: Activity): Boolean =
        activity.window?.decorView?.hasWindowFocus() == true

    private fun alive(activity: Activity): Boolean =
        !activity.isFinishing && !activity.isDestroyed

    /**
     * First valid focusable control: the screen's key views (and
     * their descendants, e.g. sidebar nav items) in order, then any
     * shown/enabled/focusable descendant of the decor.
     */
    private fun findRecoveryFocus(activity: Activity): View? {
        val screen = activity.javaClass.simpleName
        for (id in keyViews[screen].orEmpty()) {
            val root = activity.findViewById<View>(id) ?: continue
            firstFocusable(root)?.let { return it }
        }
        val decor = activity.window?.decorView ?: return null
        return firstFocusable(decor)
    }

    private fun firstFocusable(view: View): View? {
        if (!view.isShown || view.visibility != View.VISIBLE) return null
        if (view.isFocusable && view.isEnabled &&
            focusActual(view) == "focus-valid"
        ) {
            return view
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                firstFocusable(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    /**
     * Focus fault path shared by screen-entry, global-focus and
     * D-pad checks: after settle, if focus is still invalid while
     * resumed/window-focused, try to recover it to a valid key
     * control and report only when recovery fails or focus is
     * still invalid at the confirm recheck.
     */
    private fun checkFocusAfterSettle(activity: Activity, action: String) {
        val decor = activity.window?.decorView ?: return
        decor.postDelayed({
            if (!alive(activity)) return@postDelayed
            val invalidView = activity.currentFocus
            val actual = focusActual(invalidView)
            if (!UiMonitorPolicy.shouldAttemptFocusRecovery(
                    focusValid = actual == "focus-valid",
                    activityResumed = isResumed(activity),
                    windowFocused = windowFocused(activity),
                )
            ) {
                return@postDelayed
            }
            // Recovery attempt; if no valid control exists the
            // confirm recheck below still reports honestly.
            findRecoveryFocus(activity)
                ?.takeIf { it !== invalidView }
                ?.requestFocus()
            decor.postDelayed({
                if (!alive(activity)) return@postDelayed
                val stillActual = focusActual(activity.currentFocus)
                if (!UiMonitorPolicy.shouldReportPersistentFault(
                        invalidAtSettle = true,
                        invalidAtConfirm = stillActual != "focus-valid",
                        activityResumed = isResumed(activity),
                        windowFocused = windowFocused(activity),
                    )
                ) {
                    return@postDelayed
                }
                report(
                    activity,
                    UiMovementMonitor.focus(action, "focus-valid", actual),
                    invalidView,
                )
            }, UiMonitorPolicy.CONFIRM_MS)
        }, UiMonitorPolicy.FOCUS_SETTLE_MS)
    }

    /**
     * Global focus monitor (owner rule 2026-12-02): focus landing
     * on a hidden/disabled/non-focusable control, or focus lost on
     * a key screen, is recovered when possible and otherwise
     * reported with time/screen/control after the settle recheck,
     * so transient rotation/layout states are not false faults.
     */
    fun install(activity: Activity) {
        synchronized(installed) {
            if (!installed.add(activity)) return
        }
        val decor = activity.window?.decorView ?: return
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            if (!alive(activity)) {
                return@addOnGlobalFocusChangeListener
            }
            if (focusActual(newFocus) != "focus-valid") {
                checkFocusAfterSettle(activity, "focus-change")
            }
        }
    }

    /**
     * Unexpected portrait configuration: the landscape lock was
     * already re-applied by the activity; report (deduped, same
     * fingerprint as the screen-entry orientation check) only if
     * portrait persists after settle+confirm while resumed and
     * window-focused.
     */
    fun onUnexpectedOrientation(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        decor.postDelayed({
            if (!alive(activity)) return@postDelayed
            val invalidAtSettle = activity.resources.configuration
                .orientation != Configuration.ORIENTATION_LANDSCAPE
            if (!invalidAtSettle) return@postDelayed
            decor.postDelayed({
                if (!alive(activity)) return@postDelayed
                val orientation = activity.resources.configuration.orientation
                if (!UiMonitorPolicy.shouldReportPersistentFault(
                        invalidAtSettle = true,
                        invalidAtConfirm =
                            orientation != Configuration.ORIENTATION_LANDSCAPE,
                        activityResumed = isResumed(activity),
                        windowFocused = windowFocused(activity),
                    )
                ) {
                    return@postDelayed
                }
                report(
                    activity,
                    UiMovementMonitor.screen(
                        action = "orientation",
                        expected = "landscape",
                        actual = orientation.toString(),
                    ),
                    null,
                )
            }, UiMonitorPolicy.CONFIRM_MS)
        }, UiMonitorPolicy.SETTLE_MS)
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
            val launcherEntry = activity.intent?.action == Intent.ACTION_MAIN
            if (!UiMovementMonitor.isTransitionAllowed(lastScreen, to, launcherEntry)) {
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
                checkFocusAfterSettle(activity, "dpad-move")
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

    private fun keyViewActual(activity: Activity, id: Int): String {
        val view = activity.findViewById<View>(id)
        return when {
            view == null -> "missing"
            view.visibility == View.GONE -> "gone"
            view.visibility != View.VISIBLE -> "not-visible"
            !view.isEnabled -> "disabled"
            view.isClickable && !view.isFocusable -> "not-focusable"
            else -> "visible-enabled"
        }
    }

    private fun orientationInvalid(activity: Activity): Boolean =
        activity.resources.configuration.orientation !=
            Configuration.ORIENTATION_LANDSCAPE

    private fun portraitWindow(activity: Activity): Boolean {
        val decor = activity.window?.decorView ?: return false
        return decor.width > 0 && decor.height > decor.width
    }

    fun verify(activity: Activity) {
        install(activity)
        val screen = activity.javaClass.simpleName
        val ids = keyViews[screen].orEmpty()
        val decor = activity.window?.decorView ?: return
        // Settle first: rotation/layout transients on screen entry
        // must not be reported as faults. Persistent faults are
        // confirmed once more before a single deduped report.
        decor.postDelayed({
            if (!alive(activity)) return@postDelayed
            val found = mutableListOf<String>()
            for (id in ids) {
                val actual = keyViewActual(activity, id)
                if (actual != "visible-enabled") {
                    found += "$screen:$actual-view"
                    report(
                        activity,
                        UiMovementMonitor.button(
                            action = "screen-entry",
                            expected = "visible-enabled",
                            actual = actual,
                        ),
                        activity.findViewById(id),
                    )
                }
            }
            val orientationBad = orientationInvalid(activity)
            val windowBad = portraitWindow(activity)
            if (orientationBad) found += "$screen:not-landscape"
            if (windowBad) found += "$screen:portrait-window"
            if (orientationBad || windowBad) {
                decor.postDelayed({
                    if (!alive(activity)) return@postDelayed
                    val orientation = activity.resources.configuration
                        .orientation
                    if (UiMonitorPolicy.shouldReportPersistentFault(
                            invalidAtSettle = orientationBad,
                            invalidAtConfirm = orientationInvalid(activity),
                            activityResumed = isResumed(activity),
                            windowFocused = windowFocused(activity),
                        )
                    ) {
                        report(
                            activity,
                            UiMovementMonitor.screen(
                                action = "orientation",
                                expected = "landscape",
                                actual = orientation.toString(),
                            ),
                            null,
                        )
                    }
                    if (UiMonitorPolicy.shouldReportPersistentFault(
                            invalidAtSettle = windowBad,
                            invalidAtConfirm = portraitWindow(activity),
                            activityResumed = isResumed(activity),
                            windowFocused = windowFocused(activity),
                        )
                    ) {
                        report(
                            activity,
                            UiMovementMonitor.screen(
                                action = "window-shape",
                                expected = "landscape-window",
                                actual = "portrait-window",
                            ),
                            null,
                        )
                    }
                }, UiMonitorPolicy.CONFIRM_MS)
            }
            // Fullscreen is re-applied on resume; system bars still
            // visible after settle are a real fault, deduped.
            val barsVisible = androidx.core.view.ViewCompat
                .getRootWindowInsets(decor)
                ?.isVisible(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                )
            if (barsVisible == true && isResumed(activity) &&
                windowFocused(activity)
            ) {
                found += "$screen:system-bars-visible"
                report(
                    activity,
                    UiMovementMonitor.screen(
                        action = "fullscreen",
                        expected = "system-bars-hidden",
                        actual = "system-bars-visible",
                    ),
                    null,
                )
            }
            verifiedScreens++
            faults = found
            // Focus: settle + recovery + confirm (shared path).
            if (ids.isNotEmpty()) {
                checkFocusAfterSettle(activity, "screen-entry")
            }
        }, UiMonitorPolicy.SETTLE_MS)
    }
}
