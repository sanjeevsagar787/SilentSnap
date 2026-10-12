package com.silentsnap

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi

/**
 * Quick Settings Tile allowing instant silent screenshot captures directly
 * from Android's swipe-down Quick Settings panel (like Wi-Fi or Flashlight).
 */
@RequiresApi(Build.VERSION_CODES.N)
class SilentSnapTileService : TileService() {

    override fun onClick() {
        super.onClick()

        val a11y = SilentSnapAccessibilityService.instance
        if (a11y == null) {
            Toast.makeText(
                this,
                "⚠️ Enable SilentSnap in Accessibility Settings first!",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Collapse the Quick Settings panel
        try {
            @Suppress("DEPRECATION")
            val closeIntent = Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            sendBroadcast(closeIntent)
        } catch (_: Exception) {}

        // Wait 350ms for the panel to slide up before taking the screenshot
        Handler(Looper.getMainLooper()).postDelayed({
            a11y.takeSilentScreenshot { success, path, error ->
                if (success && path != null) {
                    Toast.makeText(
                        this,
                        "📸 Screenshot saved to Gallery!\n$path",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "❌ Screenshot failed: $error",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }, 350)
    }
}
