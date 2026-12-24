package com.silentsnap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Dedicated Foreground Service for real-time live audio streaming.
 * Uses FOREGROUND_SERVICE_TYPE_MICROPHONE while live microphone streaming is active.
 * Holds CPU WakeLock and WifiLock to prevent Android OS from sleeping or throttling audio.
 */
class LiveAudioStreamingService : Service() {

    companion object {
        private const val TAG = "LiveAudioStreamingService"
        const val CHANNEL_ID = "silentsnap_live_audio_channel"
        const val NOTIFICATION_ID = 1003

        @Volatile var isRunning: Boolean = false
            private set

        @Volatile var isForegroundActive: Boolean = false
            private set

        @Volatile var lastStartError: String = ""
            private set

        @Volatile private var startLatch: CountDownLatch? = null

        fun start(context: Context) {
            startAndWait(context, 0L)
        }

        fun startAndWait(context: Context, timeoutMs: Long = 3500L): Boolean {
            if (isRunning && isForegroundActive) {
                lastStartError = ""
                return true
            }

            val latch = CountDownLatch(1)
            startLatch = latch
            lastStartError = ""

            try {
                val intent = Intent(context.applicationContext, LiveAudioStreamingService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            } catch (e: Exception) {
                val msg = "${e.javaClass.simpleName}: ${e.message ?: "startForegroundService failed"}"
                lastStartError = msg
                isForegroundActive = false
                Log.e(TAG, "Failed to start LiveAudioStreamingService: $msg", e)
                latch.countDown()
                return false
            }

            if (timeoutMs <= 0L) {
                return isForegroundActive
            }

            return try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                isForegroundActive
            } catch (_: InterruptedException) {
                isForegroundActive
            }
        }

        fun stop(context: Context) {
            try {
                val intent = Intent(context.applicationContext, LiveAudioStreamingService::class.java)
                context.applicationContext.stopService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop LiveAudioStreamingService", e)
            }
            isForegroundActive = false
            startLatch?.countDown()
            startLatch = null
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        val ok = ensureForeground()
        if (ok) {
            acquireLocks()
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isForegroundActive) {
            val ok = ensureForeground()
            if (ok) {
                acquireLocks()
            } else {
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            startLatch?.countDown()
        }
        return START_NOT_STICKY
    }

    private fun ensureForeground(): Boolean {
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
            lastStartError = ""
            Log.i(TAG, "LiveAudioStreamingService entered foreground (MICROPHONE type)")
            true
        } catch (e: Exception) {
            val msg = "${e.javaClass.simpleName}: ${e.message ?: "startForeground failed"}"
            lastStartError = msg
            isForegroundActive = false
            Log.e(TAG, "Failed to startForeground for live audio streaming: $msg", e)
            false
        } finally {
            startLatch?.countDown()
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SilentSnap:LiveAudioWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire(2 * 60 * 60 * 1000L) // 2 hour max safety timeout
                }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "SilentSnap:LiveAudioWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            Log.i(TAG, "Acquired WakeLock & WifiLock for uninterrupted live audio streaming")
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire WakeLock/WifiLock: ${e.message}")
        }
    }

    override fun onDestroy() {
        isRunning = false
        isForegroundActive = false
        startLatch?.countDown()
        startLatch = null
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            wakeLock = null
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
            wifiLock = null
            Log.i(TAG, "Released WakeLock & WifiLock for live audio")
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing locks: ${e.message}")
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SilentSnap Live Audio",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Real-time live microphone stream relay"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🎙️ SilentSnap Live Audio Active")
            .setContentText("Microphone audio is live streaming in background")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
