package com.silentsnap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * BroadcastReceiver for the "Snap Screen" notification action button.
 * Takes a silent screenshot even when the main app is closed in the background.
 */
class ScreenshotActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.silentsnap.ACTION_SNAP_NOW") {
            // Close / collapse the notification shade
            try {
                @Suppress("DEPRECATION")
                val closeIntent = Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
                context.sendBroadcast(closeIntent)
            } catch (_: Exception) {}

            val a11y = SilentSnapAccessibilityService.instance
            if (a11y == null) {
                Toast.makeText(
                    context,
                    "⚠️ SilentSnap Accessibility Service is not running!",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            // Wait 350ms for the notification shade to slide up completely
            Handler(Looper.getMainLooper()).postDelayed({
                a11y.takeSilentScreenshot { success, path, error ->
                    if (success && path != null) {
                        Toast.makeText(
                            context,
                            "📸 Screenshot saved to Gallery!\n$path",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            context,
                            "❌ Screenshot failed: $error",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }, 350)
        }
    }
}
