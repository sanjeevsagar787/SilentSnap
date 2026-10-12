package com.silentsnap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * BroadcastReceiver triggered automatically when the phone completes booting.
 * Restores SilentSnap Background Service and Remote HTTP Server so everything works
 * like a native system app after device restart without opening the app!
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SilentSnapBootReceiver"
        const val PREFS_NAME = "SilentSnapPrefs"
        const val KEY_BG_SERVICE_ENABLED = "background_service_enabled"
        const val KEY_REMOTE_SERVER_ENABLED = "remote_server_enabled"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(TAG, "Received boot/system broadcast action: $action")

        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )

        if (action in validActions) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            // Default to true if user previously activated background service or on first run
            val bgEnabled = prefs.getBoolean(KEY_BG_SERVICE_ENABLED, true)
            val remoteEnabled = prefs.getBoolean(KEY_REMOTE_SERVER_ENABLED, true)

            if (bgEnabled) {
                try {
                    val serviceIntent = Intent(context, BackgroundCaptureService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                    Log.i(TAG, "BackgroundCaptureService auto-started on boot")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start BackgroundCaptureService on boot", e)
                }
            }

            if (remoteEnabled) {
                try {
                    RemoteHttpServer.start(context, 8080)
                    Log.i(TAG, "RemoteHttpServer auto-started on boot at port 8080")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start RemoteHttpServer on boot", e)
                }
            }

            // Also restore Cloud Sync with hosted Node.js server
            try {
                CloudSyncManager.start(context)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start CloudSyncManager on boot", e)
            }
        }
    }
}
