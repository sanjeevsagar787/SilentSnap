package com.silentsnap

import android.widget.Toast
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate

class MainActivity : ReactActivity() {

  override fun getMainComponentName(): String = "SilentSnap"

  override fun createReactActivityDelegate(): ReactActivityDelegate =
      DefaultReactActivityDelegate(this, mainComponentName, fabricEnabled)

  override fun onResume() {
    super.onResume()
    // When user returns or opens the app (even after swiping from Recents), auto-snap stops!
    if (SilentSnapAccessibilityService.isAutoSnapRunning) {
      val count = SilentSnapAccessibilityService.instance?.stopAutoSnap() ?: 0
      Toast.makeText(
        this,
        "🛑 Auto-snap stopped! Captured $count screenshot(s).",
        Toast.LENGTH_LONG
      ).show()
    }
  }
}
