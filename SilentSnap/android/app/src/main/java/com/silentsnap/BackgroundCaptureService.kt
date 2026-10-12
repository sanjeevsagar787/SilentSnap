package com.silentsnap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service ensuring SilentSnap remains active in the background like a system app.
 * Provides an ongoing notification with a "Snap Screen" action and manages persistent
 * Auto-Snap captures even when the app is swiped away from recent apps.
 */
class BackgroundCaptureService : Service() {

    companion object {
        const val CHANNEL_ID = "silentsnap_foreground_channel"
        const val NOTIFICATION_ID = 1001
        var isRunning: Boolean = false
            private set

        fun updateNotification(context: Context, isAutoSnap: Boolean, count: Int = 0) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                0,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(openPendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            if (isAutoSnap) {
                builder.setContentTitle("📸 Auto-Snapping Active ($count saved)")
                    .setContentText("Snapping every 5s • Open app to stop")
            } else {
                val snapIntent = Intent(context, ScreenshotActionReceiver::class.java).apply {
                    action = "com.silentsnap.ACTION_SNAP_NOW"
                }
                val snapPendingIntent = PendingIntent.getBroadcast(
                    context,
                    1,
                    snapIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentTitle("SilentSnap is Active")
                    .setContentText("Tap 'Snap Screen' to capture screen silently from any app")
                    .addAction(android.R.drawable.ic_menu_camera, "📸 Snap Screen", snapPendingIntent)
            }

            try {
                manager.notify(NOTIFICATION_ID, builder.build())
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        val notification = buildForegroundNotification()
        startForeground(NOTIFICATION_ID, notification)
        CloudSyncManager.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Crucial: When the app is swiped away from Recents, keep this foreground service alive!
        // Do NOT call stopSelf().
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SilentSnap Background Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps SilentSnap running in the background for quick screenshots"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snapIntent = Intent(this, ScreenshotActionReceiver::class.java).apply {
            action = "com.silentsnap.ACTION_SNAP_NOW"
        }
        val snapPendingIntent = PendingIntent.getBroadcast(
            this,
            1,
            snapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SilentSnap is Active")
            .setContentText("Tap 'Snap Screen' to capture screen silently from any app")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_menu_camera,
                "📸 Snap Screen",
                snapPendingIntent
            )
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        // Keep CloudSyncManager alive if enabled by user
        super.onDestroy()
    }
}
