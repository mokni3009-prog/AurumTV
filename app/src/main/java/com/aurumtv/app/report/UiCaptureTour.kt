package com.aurumtv.app.report

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import com.aurumtv.app.BuildConfig

/**
 * Dev-only automatic UI capture tour (owner order 2026-12-02): the app
 * captures its own interfaces from inside and sends each capture as a
 * generic `ui-capture` report so the real app can be compared against
 * the interactive prototype screen by screen.
 *
 * Privacy: same exception as [DevErrorScreenshot] — app windows only,
 * every text/data region opaque-redacted before compression, report text
 * carries only a generic screen ID + viewport metadata. No URLs,
 * credentials, names, search text or input contents.
 *
 * Coverage: passive capture on resume for every screen the user
 * reaches (splash, add-list/login, detail, player, equalizer, …),
 * plus one automated read-only tour of the sidebar screens
 * (Recherche, Live TV, Movies, Séries, Favori, Settings, Profile)
 * the first time Live TV is reached after install/update. The tour
 * only navigates; it never edits, deletes, imports or plays content.
 * Detail/player/popups are captured passively when reached, because
 * automating them would require selecting user content and starting
 * streams. Runs once per install/update (keyed by lastUpdateTime).
 */
object UiCaptureTour {

    private const val PREFS = "ui_capture_tour"
    private const val STEP_DELAY_MS = 1_400L

    private val handler = Handler(Looper.getMainLooper())
    private val capturedThisRun = HashSet<String>()
    @Volatile private var tourRunning = false
    @Volatile private var tourDone = false

    private fun screenId(activity: Activity): String = when (activity.javaClass.simpleName) {
        "SplashActivity" -> "splash"
        "AddListActivity" -> "add-list"
        "SearchActivity" -> "recherche"
        "LiveTvActivity" -> "live-tv"
        "MoviesActivity" -> "movies"
        "SeriesActivity" -> "series"
        "FavoritesActivity" -> "favori"
        "SettingsActivity" -> "settings"
        "ProfileActivity" -> "profile"
        "DetailActivity" -> "detail"
        "PlayerActivity" -> "player"
        "EqualizerActivity" -> "equalizer"
        else -> "other"
    }

    private fun tourKey(context: Context): Long = try {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    } catch (_: Throwable) {
        0L
    }

    private fun alreadyDone(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getLong("done_key", -1L) == tourKey(context)
    }

    private fun markDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong("done_key", tourKey(context)).apply()
    }

    /** Called on every activity resume (dev screenshot install hook). */
    fun onResumed(activity: Activity) {
        if (!BuildConfig.DEV_ERROR_SCREENSHOT) return
        val id = screenId(activity)
        // Passive capture: once per screen per process run.
        if (capturedThisRun.add(id)) {
            handler.postDelayed({ capture(activity, id) }, 600L)
        }
        if (id == "live-tv" && !tourRunning && !tourDone &&
            !alreadyDone(activity)
        ) {
            tourRunning = true
            handler.postDelayed({ runTour(activity) }, STEP_DELAY_MS)
        }
    }

    /** Capture a popup/dialog state under a generic ID. */
    fun capturePopup(activity: Activity, popupId: String) = capture(activity, popupId)

    private fun capture(activity: Activity, screenId: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val metrics = activity.resources.displayMetrics
        val orientation = if (
            activity.resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        ) "landscape" else "portrait"
        ErrorReporter.reportTechnical(
            activity, ErrorReporter.TYPE_UI_CAPTURE,
            "ui-capture", screenId,
            mapOf(
                "screenId" to screenId,
                "viewportWidthPx" to metrics.widthPixels.toString(),
                "viewportHeightPx" to metrics.heightPixels.toString(),
                "densityDpi" to metrics.densityDpi.toString(),
                "orientation" to orientation,
            ),
        )
    }

    private fun runTour(start: Activity) {
        val steps = listOf(
            "SearchActivity", "MoviesActivity", "SeriesActivity",
            "FavoritesActivity", "SettingsActivity", "ProfileActivity",
        )
        var delay = 0L
        for (step in steps) {
            delay += STEP_DELAY_MS
            handler.postDelayed({
                try {
                    val intent = Intent().setClassName(
                        start.packageName, "com.aurumtv.app.ui.$step",
                    )
                    start.startActivity(intent)
                    start.overridePendingTransition(0, 0)
                } catch (_: Throwable) {
                    // Screen unreachable: passive capture still applies.
                }
            }, delay)
        }
        handler.postDelayed({
            try {
                val intent = Intent().setClassName(
                    start.packageName, "com.aurumtv.app.ui.LiveTvActivity",
                ).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("dev_capture_popups", true)
                start.startActivity(intent)
                start.overridePendingTransition(0, 0)
            } catch (_: Throwable) {
            }
            tourRunning = false
            tourDone = true
            markDone(start)
        }, delay + STEP_DELAY_MS)
    }
}
