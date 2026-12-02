package com.aurumtv.app.report

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.aurumtv.app.BuildConfig
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * TEMPORARY development-only automatic screenshot for error reports.
 *
 * Owner decision 2026-12-02: capture the current app interface
 * automatically at error time, with no button or prompt. Only app
 * windows are drawn (activity + DialogFragment windows), never the
 * keyboard or another app. Every EditText/input region is painted
 * opaque before compression, so typed URLs, account data and search
 * text cannot appear. Other UI remains visible by owner decision.
 *
 * Removal: set BuildConfig.DEV_ERROR_SCREENSHOT=false for an instant
 * disable, or delete this file plus its ErrorReporter call.
 */
object DevErrorScreenshot {

    data class Capture(
        val base64Jpeg: String,
        val width: Int,
        val height: Int,
        val jpegBytes: Int,
        val redactedInputCount: Int,
        val capturedAtMs: Long,
        val fromCache: Boolean,
    )

    private const val MAX_WIDTH = 960
    private const val MAX_JPEG_BYTES = 160 * 1024
    private const val CAPTURE_WAIT_MS = 700L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dialogRoots = Collections.synchronizedList(mutableListOf<WeakReference<View>>())
    private val registeredActivities: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    @Volatile private var currentActivity: WeakReference<Activity>? = null
    @Volatile private var cached: Capture? = null
    @Volatile private var lifecycleRegistered = false

    fun install(application: Application) {
        if (!BuildConfig.DEV_ERROR_SCREENSHOT || lifecycleRegistered) return
        lifecycleRegistered = true
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityResumed(activity: Activity) {
                    currentActivity = WeakReference(activity)
                    registerDialogTracking(activity)
                    // Warm the last-frame cache for crash/ANR paths where
                    // the main thread may no longer be able to draw.
                    // One cached-frame refresh per resume only: drawing +
                    // JPEG on main is heavy on low-end devices (ANR).
                    mainHandler.postDelayed({ refreshCache() }, 350L)
                    UiCaptureTour.onResumed(activity)
                }
                override fun onActivityPaused(activity: Activity) {
                    refreshCache()
                }
                override fun onActivityStopped(activity: Activity) {
                    if (currentActivity?.get() === activity) currentActivity = null
                }
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) {
                    if (currentActivity?.get() === activity) currentActivity = null
                }
            },
        )
    }

    private fun registerDialogTracking(activity: Activity) {
        val appCompat = activity as? AppCompatActivity ?: return
        synchronized(registeredActivities) {
            if (!registeredActivities.add(activity)) return
        }
        appCompat.supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentStarted(fm: FragmentManager, fragment: Fragment) {
                    val dialog = fragment as? DialogFragment ?: return
                    dialog.dialog?.window?.decorView?.let { root ->
                        synchronized(dialogRoots) {
                            dialogRoots.removeAll { it.get() == null || it.get() === root }
                            dialogRoots.add(WeakReference(root))
                        }
                    }
                }

                override fun onFragmentStopped(fm: FragmentManager, fragment: Fragment) {
                    val dialog = fragment as? DialogFragment ?: return
                    val root = dialog.dialog?.window?.decorView
                    synchronized(dialogRoots) {
                        dialogRoots.removeAll { it.get() == null || it.get() === root }
                    }
                }
            },
            true,
        )
    }

    /** Capture now; falls back to the last rendered app frame. */
    fun capture(): Capture? {
        if (!BuildConfig.DEV_ERROR_SCREENSHOT) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return captureOnMain(fromCache = false) ?: cached?.copy(fromCache = true)
        }
        val result = AtomicReference<Capture?>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                result.set(captureOnMain(fromCache = false))
            } catch (_: Throwable) {
                result.set(null)
            } finally {
                latch.countDown()
            }
        }
        val completed = try {
            latch.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (completed) {
            result.get() ?: cached?.copy(fromCache = true)
        } else {
            cached?.copy(fromCache = true)
        }
    }

    private fun refreshCache() {
        if (!BuildConfig.DEV_ERROR_SCREENSHOT) return
        captureOnMain(fromCache = false)
    }

    private fun captureOnMain(fromCache: Boolean): Capture? {
        val activity = currentActivity?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) return null
        val activityRoot = activity.window?.decorView ?: return null
        if (activityRoot.width <= 0 || activityRoot.height <= 0) return null

        val roots = mutableListOf(activityRoot)
        synchronized(dialogRoots) {
            dialogRoots.removeAll { it.get() == null }
            roots += dialogRoots.mapNotNull { it.get() }
                .filter { it !== activityRoot && it.width > 0 && it.height > 0 && it.isShown }
        }

        val scale = minOf(1f, MAX_WIDTH.toFloat() / activityRoot.width.toFloat())
        val outWidth = maxOf(1, (activityRoot.width * scale).toInt())
        val outHeight = maxOf(1, (activityRoot.height * scale).toInt())
        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)

        val activityLocation = IntArray(2).also { activityRoot.getLocationOnScreen(it) }
        var redacted = 0
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }

        for (root in roots) {
            val location = IntArray(2).also { root.getLocationOnScreen(it) }
            val left = ((location[0] - activityLocation[0]) * scale).toInt()
            val top = ((location[1] - activityLocation[1]) * scale).toInt()
            val save = canvas.save()
            canvas.translate(left.toFloat(), top.toFloat())
            canvas.scale(scale, scale)
            try {
                root.draw(canvas)
            } catch (_: Throwable) {
                // A partially drawn app frame is still useful; input
                // redaction below runs regardless.
            }
            // Redact after drawing this window and before any later
            // window is composited. Coordinates are in root space
            // because the canvas transform is still active.
            for (field in collectInputFields(root)) {
                val fieldLocation = IntArray(2).also { field.getLocationOnScreen(it) }
                val rect = Rect(
                    fieldLocation[0] - location[0] - 4,
                    fieldLocation[1] - location[1] - 4,
                    fieldLocation[0] - location[0] + field.width + 4,
                    fieldLocation[1] - location[1] + field.height + 4,
                )
                canvas.drawRect(rect, paint)
                redacted++
            }
            canvas.restoreToCount(save)
        }

        val jpeg = compress(bitmap)
        bitmap.recycle()
        if (jpeg == null) return null
        val capture = Capture(
            base64Jpeg = Base64.encodeToString(jpeg, Base64.NO_WRAP),
            width = outWidth,
            height = outHeight,
            jpegBytes = jpeg.size,
            redactedInputCount = redacted,
            capturedAtMs = System.currentTimeMillis(),
            fromCache = fromCache,
        )
        cached = capture
        return capture
    }

    private fun collectInputFields(root: View): List<View> {
        val out = mutableListOf<View>()
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view is EditText || view.javaClass.name.contains("EditText")) {
                out += view
                return
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return out
    }

    private fun compress(bitmap: Bitmap): ByteArray? {
        for (quality in intArrayOf(72, 58, 44, 32)) {
            val stream = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)) continue
            val bytes = stream.toByteArray()
            if (bytes.size <= MAX_JPEG_BYTES || quality == 32) return bytes
        }
        return null
    }
}
