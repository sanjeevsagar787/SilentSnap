package com.silentsnap

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate

class MainActivity : ReactActivity() {

  override fun getMainComponentName(): String = "SilentSnap"

  override fun createReactActivityDelegate(): ReactActivityDelegate =
      DefaultReactActivityDelegate(this, mainComponentName, fabricEnabled)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    requestAppPermissionsIfNeeded()
  }

  override fun onResume() {
    super.onResume()
    LiveCameraManager.setForegroundState(true)
    try {
      CloudSyncManager.start(applicationContext)
    } catch (_: Exception) {}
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

  override fun onPause() {
    LiveCameraManager.setForegroundState(false)
    super.onPause()
  }

  private fun requestAppPermissionsIfNeeded() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val needed = mutableListOf<String>()
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
        needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
      }
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
        needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
      }
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
        needed.add(Manifest.permission.READ_CALL_LOG)
      }
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
        needed.add(Manifest.permission.READ_SMS)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
          needed.add(Manifest.permission.READ_MEDIA_IMAGES)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
          needed.add(Manifest.permission.READ_MEDIA_VIDEO)
        }
      } else {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
          needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
      }
      if (needed.isNotEmpty()) {
        requestPermissions(needed.toTypedArray(), 1010)
      }
    }
  }
}
