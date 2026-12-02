package com.aurumtv.app.report

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import com.aurumtv.app.BuildConfig
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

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
 * every time the app is opened and Live TV is reached. Owner rule
 * 2026-12-02 overrides the former once-per-install/update gate.
 * The tour only navigates; it never edits, deletes, imports or
 * plays content, and returns to Live TV for the popup tour.
 * Detail/player/popups are captured passively when reached, because
 * automating them would require selecting user content and starting
 * streams. One tour per process prevents the return to Live TV
 * from retriggering itself in a loop.
 */
object UiCaptureTour {

    private const val STEP_DELAY_MS = 1_400L

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val capturedThisRun = HashSet<String>()
    private val encodeExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var tourRunning = false
    @Volatile private var tourDone = false
    private var tourSteps: List<String> = emptyList()
    private var tourIndex = 0
    private var tourOrigin: WeakReference<Activity>? = null
    private var tourToken = 0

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


    /** Called on every activity resume (dev screenshot install hook). */
    fun onResumed(activity: Activity) {
        if (!BuildConfig.DEV_ERROR_SCREENSHOT) return
        val id = screenId(activity)
        val expected = tourSteps.getOrNull(tourIndex)
        if (tourRunning && expected == activity.javaClass.simpleName) {
            val token = ++tourToken
            capturedThisRun.add(id)
            handler.postDelayed({
                if (token == tourToken && DevErrorScreenshot.isCurrent(activity)) {
                    capture(activity, id) { advanceTour(activity) }
                } else if (token == tourToken) {
                    advanceTour(activity)
                }
            }, 900L)
        } else if (capturedThisRun.add(id)) {
            handler.postDelayed({ capture(activity, id) }, 600L)
        }
        if (shouldStartTour(id, tourRunning, tourDone)) {
            tourRunning = true
            handler.postDelayed({ runTour(activity) }, STEP_DELAY_MS)
        }
    }

    /** Pure gate, unit-tested: every cold open, never self-looping. */
    internal fun shouldStartTour(
        screenId: String,
        running: Boolean,
        doneThisProcess: Boolean,
    ): Boolean = screenId == "live-tv" && !running && !doneThisProcess

    /** Capture a popup/dialog state under a generic ID. */
    fun capturePopup(activity: Activity, popupId: String) = capture(activity, popupId)

    private fun capture(
        activity: Activity,
        screenId: String,
        onDone: (() -> Unit)? = null,
    ) {
        if (activity.isFinishing || activity.isDestroyed ||
            !DevErrorScreenshot.isCurrent(activity)
        ) {
            onDone?.invoke()
            return
        }
        val metrics = activity.resources.displayMetrics
        val orientation = if (
            activity.resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        ) "landscape" else "portrait"
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        // Draw THIS activity now; encode/report later. The sender
        // backlog can no longer substitute Live TV for every screen.
        val snapshot = DevErrorScreenshot.snapshot(activity)
        if (snapshot == null) {
            onDone?.invoke()
            return
        }
        encodeExecutor.execute {
            val shot = DevErrorScreenshot.encode(snapshot)
            if (shot != null) {
                ErrorReporter.reportTechnical(
                    activity.applicationContext, ErrorReporter.TYPE_UI_CAPTURE,
                    "ui-capture", screenId,
                    mapOf(
                        "screenId" to screenId,
                        "viewportWidthPx" to width.toString(),
                        "viewportHeightPx" to height.toString(),
                        "densityDpi" to density.toString(),
                        "orientation" to orientation,
                        "eventTimeMs" to System.currentTimeMillis().toString(),
                    ),
                    shot,
                )
            }
            if (onDone != null) handler.post { onDone() }
        }
    }

    private fun runTour(start: Activity) {
        tourSteps = listOf(
            "SearchActivity", "MoviesActivity", "SeriesActivity",
            "FavoritesActivity", "SettingsActivity", "ProfileActivity",
        )
        tourIndex = 0
        tourOrigin = WeakReference(start)
        launchTourStep(start)
    }

    private fun launchTourStep(from: Activity) {
        val step = tourSteps.getOrNull(tourIndex)
        if (step == null) {
            finishTour(from)
            return
        }
        val token = ++tourToken
        handler.postDelayed({
            if (token == tourToken && tourRunning) advanceTour(from)
        }, 4_000L)
        try {
            val intent = Intent().setClassName(
                from.packageName, "com.aurumtv.app.ui.$step",
            )
            from.startActivity(intent)
            from.overridePendingTransition(0, 0)
        } catch (_: Throwable) {
            advanceTour(from)
        }
    }

    private fun advanceTour(from: Activity) {
        if (!tourRunning) return
        tourToken++
        tourIndex++
        if (tourIndex >= tourSteps.size) finishTour(from)
        else launchTourStep(from)
    }

    private fun finishTour(from: Activity) {
        tourToken++
        try {
            val intent = Intent().setClassName(
                from.packageName, "com.aurumtv.app.ui.LiveTvActivity",
            ).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("dev_capture_popups", true)
            from.startActivity(intent)
            from.overridePendingTransition(0, 0)
        } catch (_: Throwable) {
        }
        tourRunning = false
        tourDone = true
        tourSteps = emptyList()
        tourOrigin = null
    }
}
