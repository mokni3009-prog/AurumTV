package com.aurumtv.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.settings.LocaleHelper
import java.lang.ref.WeakReference

/**
 * Base for every AURUM TV activity (navigation plan §0): force landscape
 * + force full screen on every activity, locale from the language
 * setting (FR/EN/AR + RTL), DPAD_CENTER long-press routing (500 ms,
 * decision 41) and the double-BACK final exit (decision 46).
 */
abstract class AurumActivity : AppCompatActivity() {

    /** True on root content screens: BACK runs the double-BACK exit. */
    protected open val exitOnBack: Boolean = false

    /** Request focus on a view as soon as it is laid out (initial focus per screen). */
    protected fun focusSoon(view: View) {
        view.post { view.requestFocus() }
    }

    private val longPressHandlers = HashMap<Int, () -> Boolean>()
    private var centerDownAt = 0L
    private var centerLongFired = false
    private var centerDownView: WeakReference<View>? = null
    private val longPressHandler = Handler(Looper.getMainLooper())
    private var backArmedAt = 0L

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyFullScreen()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    UiMonitor.onBackPressed(this@AurumActivity)
                    onAurumBack()
                }
            },
        )
    }

    override fun onResume() {
        super.onResume()
        applyFullScreen()
        ErrorReporter.setPhase(
            when (javaClass.simpleName) {
                "SplashActivity" -> "splash"
                "AddListActivity" -> "add-list"
                "LiveTvActivity" -> "live-tv"
                "MoviesActivity" -> "movies"
                "SeriesActivity" -> "series"
                "FavoritesActivity" -> "favorites"
                "DetailActivity" -> "detail"
                "PlayerActivity" -> "playing"
                "SettingsActivity", "EqualizerActivity" -> "settings"
                "ProfileActivity" -> "profiles"
                else -> "idle"
            },
        )
        ErrorReporter.markSessionActivity(this, javaClass.simpleName)
        UiMonitor.onResumed(this)
        UiMonitor.verify(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            ErrorReporter.reportTechnical(
                this, ErrorReporter.TYPE_UI_ERROR, "ui",
                "unexpected-orientation",
                mapOf(
                    "screen" to javaClass.simpleName,
                    "orientation" to newConfig.orientation.toString(),
                ),
            )
            applyFullScreen()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Returning from a dialog, the keyboard, or another app can
        // restore the system bars; full screen is re-applied, not
        // assumed from the onCreate call.
        if (hasFocus) applyFullScreen()
    }

    private fun applyFullScreen() {
        // Fixed landscape, never sensor-landscape: sensor mode can flip
        // 180° when a new section activity starts on a phone held in
        // reverse landscape (owner defect 2026-12-02: interface spins).
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        AurumFullScreen.apply(window)
        requestFullHdDisplayMode()
    }

    /**
     * Frame-rate matching (image spec 179): request the supported
     * display mode at the current resolution whose refresh is the
     * closest integer multiple of the stream frame rate.
     */
    fun requestFrameRateDisplayMode(streamFrameRate: Float) {
        if (streamFrameRate <= 0f) return
        try {
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay ?: return
            val modes = display.supportedModes ?: return
            if (modes.isEmpty()) return
            val current = display.mode
            val choices = modes.map {
                com.aurumtv.app.report.ImageQualityMonitor.DisplayModeChoice(
                    it.physicalWidth, it.physicalHeight, it.refreshRate,
                )
            }
            val index = com.aurumtv.app.report.ImageQualityMonitor
                .chooseDisplayModeIndex(
                    choices, current.physicalWidth,
                    current.physicalHeight, streamFrameRate,
                )
            if (index < 0) return
            val chosen = modes[index]
            val attrs = window.attributes
            if (attrs.preferredDisplayModeId != chosen.modeId) {
                attrs.preferredDisplayModeId = chosen.modeId
                window.attributes = attrs
            }
        } catch (_: Throwable) {
            // Display mode request is best-effort; never block UI.
        }
    }

    /**
     * Full HD rendering resolution (owner order 2026-12-02): request
     * the display mode closest to 1920x1080 that the panel actually
     * supports. This is resolution only — layout stays responsive
     * with no fixed dimensions. A panel below Full HD (e.g. 720p
     * phone) physically cannot exceed its native mode; the highest
     * supported mode at or below Full HD is requested instead.
     */
    private fun requestFullHdDisplayMode() {
        try {
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay ?: return
            val modes = display.supportedModes ?: return
            if (modes.isEmpty()) return
            val targetArea = 1920L * 1080L
            val exact = modes.filter {
                it.physicalWidth == 1920 && it.physicalHeight == 1080
            }
            val chosen = when {
                exact.isNotEmpty() -> exact.maxByOrNull { it.refreshRate }
                else -> modes.filter {
                    it.physicalWidth.toLong() * it.physicalHeight <= targetArea
                }.maxWithOrNull(
                    compareBy(
                        { it.physicalWidth.toLong() * it.physicalHeight },
                        { it.refreshRate },
                    ),
                ) ?: modes.minByOrNull {
                    it.physicalWidth.toLong() * it.physicalHeight
                }
            } ?: return
            val attrs = window.attributes
            if (attrs.preferredDisplayModeId != chosen.modeId) {
                attrs.preferredDisplayModeId = chosen.modeId
                window.attributes = attrs
            }
        } catch (_: Throwable) {
            // Display mode request is best-effort; never block UI.
        }
    }

    /**
     * Register a D-pad long-press (DPAD_CENTER held 500 ms) for a view.
     * Touch long-press is attached separately with [LongPressHelper].
     */
    fun registerLongPress(view: View, handler: () -> Boolean) {
        longPressHandlers[System.identityHashCode(view)] = handler
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                longPressHandlers.remove(System.identityHashCode(v))
            }
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        UiMonitor.onTouch(this, event)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        UiMonitor.onKey(this, event)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        centerDownAt = System.currentTimeMillis()
                        centerLongFired = false
                        centerDownView = WeakReference(currentFocus)
                        longPressHandler.postDelayed(
                            {
                                val view = centerDownView?.get()
                                val key = view?.let { System.identityHashCode(it) }
                                val handler = key?.let { longPressHandlers[it] }
                                if (handler != null && System.currentTimeMillis() - centerDownAt >= UiConstants.LONG_PRESS_MS) {
                                    centerLongFired = true
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    handler()
                                }
                            },
                            UiConstants.LONG_PRESS_MS,
                        )
                    }
                    // Do NOT consume DOWN: the click still happens on UP.
                }
                KeyEvent.ACTION_UP -> {
                    longPressHandler.removeCallbacksAndMessages(null)
                    if (centerLongFired) {
                        centerLongFired = false
                        return true // Swallow the click after a long-press.
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * BACK: one press per layer. Root screens ([exitOnBack]) run the
     * double-BACK exit (decision 46): 1st press toasts
     * «انقر مرة أخرى للخروج», 2nd press (within 2 s) opens the golden
     * confirm popup with initial focus «Annuler». Other screens
     * override this to go back one layer.
     */
    protected open fun onAurumBack() {
        if (!exitOnBack) {
            finish()
            return
        }
        val now = System.currentTimeMillis()
        if (now - backArmedAt < UiConstants.DOUBLE_BACK_MS) {
            backArmedAt = 0L
            showExitConfirm()
        } else {
            backArmedAt = now
            Toast.makeText(this, R.string.press_again_exit, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showExitConfirm() {
        ConfirmDialog.newInstance(
            titleRes = R.string.quit_title,
            messageRes = R.string.quit_msg,
            okRes = R.string.btn_quit,
            onOk = {
                ErrorReporter.markCleanExit(this)
                ErrorReporter.flushPendingReports(this)
                finishAffinity()
            },
        ).show(supportFragmentManager, "exit")
    }

    protected fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    protected fun startScreen(intent: Intent, finishCurrent: Boolean = false) {
        try {
            startActivity(intent)
            if (finishCurrent) finish()
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                this, ErrorReporter.TYPE_NAVIGATION_ERROR,
                "navigation", "start-screen", throwable,
                mapOf("from" to javaClass.simpleName),
            )
        }
    }
}
