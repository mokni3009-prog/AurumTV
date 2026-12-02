package com.aurumtv.app.ui

import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One full-screen policy for every AURUM TV window.
 *
 * Activities and dialog windows are separate Android windows: hiding the
 * bars in an activity does not make a DialogFragment immersive. Every
 * activity therefore reapplies this on create/resume/window-focus, and
 * every dialog applies it to its own window when shown. The content is
 * laid out behind the (hidden) bars and into the display cutout area;
 * transient bars may appear on an edge swipe and then hide again.
 */
object AurumFullScreen {

    fun apply(window: Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /**
     * Prototype `.overlay` + `.sheet`: safe-centred sheet,
     * width min(520px, 92vw), max-height calc(100dvh - 36px).
     * The dialog root itself is a [MaxHeightScrollView], so tall
     * content scrolls inside the sheet instead of clipping.
     */
    fun applySheet(dialog: Dialog, root: View) {
        val window = dialog.window ?: return
        apply(window)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setDimAmount(0.72f)
        val metrics = root.resources.displayMetrics
        val widthDp = metrics.widthPixels / metrics.density
        val heightDp = metrics.heightPixels / metrics.density
        val sheetWidthPx = (min(520f, widthDp * 0.92f) * metrics.density).roundToInt()
        (root as? MaxHeightScrollView)?.maxHeightPx =
            ((heightDp - 36f).coerceAtLeast(0f) * metrics.density).roundToInt()
        window.setLayout(sheetWidthPx, WindowManager.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.CENTER)
    }

    /**
     * Prototype `.mgmt-overlay` + `.mgmt-panel`: full-height side panel,
     * width 50%, min-width min(330px, 94vw). In RTL it sits on the
     * opposite edge, mirroring the prototype.
     */
    fun applyManagementPanel(dialog: Dialog, root: View) {
        val window = dialog.window ?: return
        apply(window)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setDimAmount(0.55f)
        val metrics = root.resources.displayMetrics
        val widthDp = metrics.widthPixels / metrics.density
        val panelWidthDp = maxOf(widthDp * 0.5f, min(330f, widthDp * 0.94f))
        window.setLayout(
            (panelWidthDp * metrics.density).roundToInt(),
            WindowManager.LayoutParams.MATCH_PARENT,
        )
        val rtl = root.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        window.setGravity(if (rtl) Gravity.START else Gravity.END)
    }
}
