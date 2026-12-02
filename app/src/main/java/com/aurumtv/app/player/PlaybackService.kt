package com.aurumtv.app.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter

/**
 * Foreground service (type mediaPlayback) that keeps the process alive
 * and shows a generic notification while background playback is on.
 *
 * Privacy: the notification carries only the app name and a generic
 * "playing" label — never a stream URL, title, or channel name.
 * No MediaSession: playback itself stays owned by PlayerController in
 * the activity; this service is only the foreground anchor.
 */
class PlaybackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val notification = buildNotification(this)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (throwable: Throwable) {
            ErrorReporter.reportTechnical(
                this, ErrorReporter.TYPE_PLAYBACK_ERROR,
                "playback", "foreground-service-start-failed",
                mapOf("errorClass" to throwable.javaClass.simpleName),
            )
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
            // Already stopped.
        }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID: String = "aurum_playback"
        private const val NOTIFICATION_ID: Int = 1001

        fun start(context: Context) {
            try {
                val appContext = context.applicationContext
                ensureChannel(appContext)
                ContextCompat.startForegroundService(
                    appContext, Intent(appContext, PlaybackService::class.java),
                )
            } catch (throwable: Throwable) {
                ErrorReporter.reportTechnical(
                    context.applicationContext, ErrorReporter.TYPE_PLAYBACK_ERROR,
                    "playback", "foreground-service-start-failed",
                    mapOf("errorClass" to throwable.javaClass.simpleName),
                )
            }
        }

        fun stop(context: Context) {
            try {
                val appContext = context.applicationContext
                appContext.stopService(Intent(appContext, PlaybackService::class.java))
            } catch (_: Throwable) {
                // Stopping a service that is not running is a no-op.
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                    ?: return
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.app_name),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                    channel.setShowBadge(false)
                    manager.createNotificationChannel(channel)
                }
            } catch (_: Throwable) {
                // Notification channel is best-effort.
            }
        }

        private fun buildNotification(context: Context): Notification {
            val title = try {
                context.getString(R.string.app_name)
            } catch (_: Throwable) {
                "AURUM TV"
            }
            val text = try {
                context.getString(R.string.section_playback)
            } catch (_: Throwable) {
                "AURUM TV"
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }
    }
}
