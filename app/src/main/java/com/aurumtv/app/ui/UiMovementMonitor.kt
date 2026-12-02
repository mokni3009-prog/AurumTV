package com.aurumtv.app.ui

/**
 * Pure expected-vs-actual UI movement checks.
 *
 * Values are generic technical enums/states only. Callers must never pass
 * names, titles, search text, input, URLs, credentials, or account data.
 */
object UiMovementMonitor {

    data class Anomaly(
        val area: String,
        val operation: String,
        val action: String,
        val expected: String,
        val actual: String,
    )

    fun anomaly(
        area: String,
        operation: String,
        action: String,
        expected: String,
        actual: String,
    ): Anomaly? = if (expected == actual) {
        null
    } else {
        Anomaly(area, operation, action, expected, actual)
    }

    fun sidebarState(
        action: String,
        expectedCollapsed: Boolean,
        actualCollapsed: Boolean,
    ): Anomaly? = anomaly(
        area = "sidebar",
        operation = "sidebar-state-mismatch",
        action = action,
        expected = if (expectedCollapsed) "collapsed" else "expanded",
        actual = if (actualCollapsed) "collapsed" else "expanded",
    )

    fun sidebarHighlight(expected: String, actual: String?): Anomaly? = anomaly(
        area = "sidebar",
        operation = "sidebar-highlight-mismatch",
        action = "highlight",
        expected = expected,
        actual = actual ?: "none",
    )

    fun destination(expected: String, actual: String?): Anomaly? = anomaly(
        area = "navigation",
        operation = "wrong-destination",
        action = "section-tap",
        expected = expected,
        actual = actual ?: "none",
    )

    fun button(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "button",
        operation = "button-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun list(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "list",
        operation = "list-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun focus(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "focus",
        operation = "focus-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun click(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "button",
        operation = "click-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun navigation(action: String, expected: String, actual: String): Anomaly? =
        anomaly(
            area = "navigation",
            operation = "navigation-outcome-mismatch",
            action = action,
            expected = expected,
            actual = actual,
        )

    private val sidebarScreens = setOf(
        "SearchActivity", "LiveTvActivity", "MoviesActivity",
        "SeriesActivity", "FavoritesActivity", "SettingsActivity",
        "ProfileActivity",
    )
    private val listScreens = setOf(
        "SearchActivity", "LiveTvActivity", "MoviesActivity",
        "SeriesActivity", "FavoritesActivity",
    )

    /**
     * Prototype v49 + navigation plan allowed screen transitions.
     * [launcherEntry] is true when the resumed screen was entered
     * through the launcher intent (ACTION_MAIN): relaunching the app
     * while its process is still alive legitimately lands on Splash
     * again, whatever screen was last shown. An internal navigation
     * back to Splash (no launcher intent) stays an anomaly.
     */
    fun isTransitionAllowed(
        from: String?,
        to: String,
        launcherEntry: Boolean = false,
    ): Boolean {
        if (from == null || from == to) return true
        if (launcherEntry && to == "SplashActivity") return true
        return when (to) {
            in sidebarScreens ->
                from in sidebarScreens || from == "SplashActivity" ||
                    from == "AddListActivity" || from == "DetailActivity" ||
                    from == "PlayerActivity" || from == "EqualizerActivity"
            "DetailActivity" -> from in listScreens
            "PlayerActivity" -> from in listScreens || from == "DetailActivity"
            "EqualizerActivity" -> from == "SettingsActivity"
            "AddListActivity" ->
                from == "SplashActivity" || from == "SettingsActivity" ||
                    from == "ProfileActivity"
            "SplashActivity" -> false
            else -> true
        }
    }

    /**
     * A pending BACK expectation is only valid for the immediate
     * return transition: the BACK activity must actually be
     * finishing (internal layer-close/double-BACK leaves it resumed)
     * and the return must arrive promptly. Otherwise it expires and
     * the next resume is judged as a normal transition, so a later
     * forward navigation (e.g. to Player) is not a false anomaly.
     */
    fun backExpectationValid(
        backFrom: String?,
        backActivityFinishing: Boolean,
        ageMs: Long,
        maxAgeMs: Long = 2_000L,
    ): Boolean = backFrom != null && backActivityFinishing &&
        ageMs in 0..maxAgeMs

    /** Expected return target after BACK from [from] (same = layer). */
    fun isBackReturnAllowed(from: String, to: String): Boolean {
        if (from == to) return true
        return when (from) {
            "DetailActivity" -> to in listScreens
            "PlayerActivity" -> to in listScreens || to == "DetailActivity"
            "EqualizerActivity" -> to == "SettingsActivity"
            "AddListActivity" ->
                to == "SettingsActivity" || to == "ProfileActivity" ||
                    to == "LiveTvActivity"
            in sidebarScreens -> to in sidebarScreens
            else -> true
        }
    }

    fun screen(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "screen",
        operation = "screen-state-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )
}

/**
 * Settle policy for orientation/window/focus faults (owner batch
 * 2026-12-02): a fault is reported only when it is still present at
 * the confirm recheck after the settle interval, while the activity
 * is resumed and its window has focus. Transient rotation/layout
 * states are never reported; a real persistent portrait window or
 * focus loss still reports, once, deduped by [UiAnomalyDedup].
 * Pure and unit-tested.
 */
object UiMonitorPolicy {
    const val SETTLE_MS: Long = 850L
    const val CONFIRM_MS: Long = 400L
    const val FOCUS_SETTLE_MS: Long = 600L

    fun shouldReportPersistentFault(
        invalidAtSettle: Boolean,
        invalidAtConfirm: Boolean,
        activityResumed: Boolean,
        windowFocused: Boolean,
    ): Boolean = invalidAtSettle && invalidAtConfirm &&
        activityResumed && windowFocused

    /** Focus recovery is attempted before any focus fault report. */
    fun shouldAttemptFocusRecovery(
        focusValid: Boolean,
        activityResumed: Boolean,
        windowFocused: Boolean,
    ): Boolean = !focusValid && activityResumed && windowFocused
}

/**
 * Distinct-defect deduplication for navigation/click/focus reports:
 * same fingerprint inside the window is one report; any different
 * screen/control/action/expected/actual is a distinct defect and is
 * never hidden. Pure and unit-tested.
 */
class UiAnomalyDedup(private val windowMs: Long = 60_000L) {
    private val lastReported = HashMap<String, Long>()

    @Synchronized
    fun shouldReport(fingerprint: String, nowMs: Long): Boolean {
        val previous = lastReported[fingerprint]
        if (previous != null && nowMs - previous < windowMs) return false
        lastReported[fingerprint] = nowMs
        if (lastReported.size > 256) {
            lastReported.entries.removeAll { nowMs - it.value >= windowMs }
        }
        return true
    }
}
