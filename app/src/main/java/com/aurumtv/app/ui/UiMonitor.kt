package com.aurumtv.app.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.View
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
            verifiedScreens++
            faults = found
            if (found.isNotEmpty()) {
                ErrorReporter.reportTechnical(
                    activity, ErrorReporter.TYPE_UI_ERROR, "ui", "ui-monitor-fault",
                    mapOf(
                        "screen" to screen,
                        "faultCount" to found.size.toString(),
                        "featureId" to "touch",
                    ),
                )
            }
        }
    }
}
