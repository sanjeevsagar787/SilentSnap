package com.silentsnap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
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
            "android.intent.action.REBOOT",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )

        if (action in validActions) {
            // Support Direct Boot (before user unlocks with PIN/pattern)
            val directBootContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    context.createDeviceProtectedStorageContext()
                } catch (_: Exception) {
                    context
                }
            } else {
                context
            }

            var prefs = directBootContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            // If not found in device-protected storage, check credential storage if unlocked
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val isUnlocked = userManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N || userManager.isUserUnlocked

            if (!prefs.contains(KEY_BG_SERVICE_ENABLED) && isUnlocked) {
                try {
                    val normalPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    if (normalPrefs.contains(KEY_BG_SERVICE_ENABLED)) {
                        prefs = normalPrefs
                    }
                } catch (_: Exception) {}
            }

            // Default to true if user previously activated background service or on first run
            val bgEnabled = prefs.getBoolean(KEY_BG_SERVICE_ENABLED, true)
            val remoteEnabled = prefs.getBoolean(KEY_REMOTE_SERVER_ENABLED, true)

            Log.i(TAG, "Boot auto-start: bgEnabled=$bgEnabled, remoteEnabled=$remoteEnabled, isUnlocked=$isUnlocked")

            if (bgEnabled && !BackgroundCaptureService.isRunning) {
                try {
                    val serviceIntent = Intent(context, BackgroundCaptureService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                    Log.i(TAG, "BackgroundCaptureService auto-started on boot successfully")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start BackgroundCaptureService on boot", e)
                }
            }

            if (isUnlocked) {
                if (remoteEnabled && !RemoteHttpServer.isRunning) {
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
}
