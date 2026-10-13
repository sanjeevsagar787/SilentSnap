package com.silentsnap

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.modules.core.DeviceEventManagerModule

class SilentSnapModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), LifecycleEventListener {

    init {
        reactContext.addLifecycleEventListener(this)
    }

    override fun getName(): String = "SilentSnapModule"

    private fun sendEvent(eventName: String, params: Any?) {
        try {
            reactApplicationContext
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit(eventName, params)
        } catch (_: Exception) {}
    }

    override fun onHostResume() {
        if (SilentSnapAccessibilityService.isAutoSnapRunning) {
            val count = SilentSnapAccessibilityService.instance?.stopAutoSnap() ?: 0
            sendEvent("onAutoSnapStopped", count)
        }
    }

    override fun onHostPause() {
        // App minimized — auto-snap loop continues taking screenshots!
    }

    override fun onHostDestroy() {
        // Even if React Activity is destroyed (e.g. cleared from Recents),
        // SilentSnapAccessibilityService continues running in the background!
    }

    @ReactMethod
    fun isAccessibilityServiceEnabled(promise: Promise) {
        try {
            if (SilentSnapAccessibilityService.isServiceRunning) {
                promise.resolve(true)
                return
            }

            val expectedServiceName = "${reactApplicationContext.packageName}/${SilentSnapAccessibilityService::class.java.canonicalName}"
            val enabledServices = Settings.Secure.getString(
                reactApplicationContext.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val isEnabled = enabledServices.split(":").any {
                it.equals(expectedServiceName, ignoreCase = true) ||
                it.contains(SilentSnapAccessibilityService::class.java.simpleName)
            }
            promise.resolve(isEnabled)
        } catch (e: Exception) {
            promise.reject("A11Y_CHECK_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun openAccessibilitySettings(promise: Promise) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactApplicationContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SETTINGS_OPEN_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun captureScreen(promise: Promise) {
        val service = SilentSnapAccessibilityService.instance
        if (service == null) {
            promise.reject(
                "SERVICE_NOT_ENABLED",
                "SilentSnap Accessibility Service is not enabled. Please enable it in Settings -> Accessibility -> Installed Services."
            )
            return
        }

        service.takeSilentScreenshot(null) { success, savedPath, error ->
            if (success && savedPath != null) {
                promise.resolve(savedPath)
            } else {
                promise.reject("CAPTURE_FAILED", error ?: "Unknown screenshot error")
            }
        }
    }

    @ReactMethod
    fun captureScreenToPath(outputPath: String, promise: Promise) {
        val service = SilentSnapAccessibilityService.instance
        if (service == null) {
            promise.reject(
                "SERVICE_NOT_ENABLED",
                "SilentSnap Accessibility Service is not enabled. Please enable it in Settings -> Accessibility -> Installed Services."
            )
            return
        }

        service.takeSilentScreenshot(outputPath) { success, savedPath, error ->
            if (success && savedPath != null) {
                promise.resolve(savedPath)
            } else {
                promise.reject("CAPTURE_FAILED", error ?: "Unknown screenshot error")
            }
        }
    }

    @ReactMethod
    fun minimizeApp() {
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            reactApplicationContext.startActivity(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @ReactMethod
    fun startAutoSnap(intervalSeconds: Double, promise: Promise) {
        val a11y = SilentSnapAccessibilityService.instance
        if (a11y == null) {
            promise.reject(
                "SERVICE_NOT_ENABLED",
                "SilentSnap Accessibility Service is not enabled. Please enable it in Settings."
            )
            return
        }

        a11y.startAutoSnap(intervalSeconds.toInt())
        minimizeApp()
        promise.resolve(true)
    }

    @ReactMethod
    fun stopAutoSnap(promise: Promise) {
        val count = SilentSnapAccessibilityService.instance?.stopAutoSnap() ?: 0
        promise.resolve(count)
    }

    @ReactMethod
    fun isAutoSnapRunning(promise: Promise) {
        promise.resolve(SilentSnapAccessibilityService.isAutoSnapRunning)
    }

    @ReactMethod
    fun getAutoSnapCount(promise: Promise) {
        promise.resolve(SilentSnapAccessibilityService.autoSnapCount)
    }

    @ReactMethod
    fun getLastCompletedCount(promise: Promise) {
        promise.resolve(SilentSnapAccessibilityService.lastCompletedCount)
    }

    @ReactMethod
    fun isOverlayPermissionGranted(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                promise.resolve(Settings.canDrawOverlays(reactApplicationContext))
            } else {
                promise.resolve(true)
            }
        } catch (e: Exception) {
            promise.reject("OVERLAY_CHECK_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun requestOverlayPermission(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (Settings.canDrawOverlays(reactApplicationContext)) {
                    promise.resolve(true)
                    return
                }
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${reactApplicationContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactApplicationContext.startActivity(intent)
                promise.resolve(true)
            } else {
                promise.resolve(true)
            }
        } catch (e: Exception) {
            promise.reject("OVERLAY_REQ_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun startFloatingButton(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !Settings.canDrawOverlays(reactApplicationContext)) {
                promise.reject("OVERLAY_PERMISSION_DENIED", "Overlay permission is required to show the floating button.")
                return
            }

            val intent = Intent(reactApplicationContext, FloatingCaptureService::class.java)
            reactApplicationContext.startService(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("START_FLOATING_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopFloatingButton(promise: Promise) {
        try {
            val intent = Intent(reactApplicationContext, FloatingCaptureService::class.java)
            reactApplicationContext.stopService(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("STOP_FLOATING_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun isFloatingButtonRunning(promise: Promise) {
        promise.resolve(FloatingCaptureService.isRunning)
    }

    @ReactMethod
    fun startBackgroundService(promise: Promise) {
        try {
            val intent = Intent(reactApplicationContext, BackgroundCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                reactApplicationContext.startForegroundService(intent)
            } else {
                reactApplicationContext.startService(intent)
            }
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean("background_service_enabled", true).apply()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("START_BG_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopBackgroundService(promise: Promise) {
        try {
            val intent = Intent(reactApplicationContext, BackgroundCaptureService::class.java)
            reactApplicationContext.stopService(intent)
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean("background_service_enabled", false).apply()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("STOP_BG_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun isBackgroundServiceRunning(promise: Promise) {
        promise.resolve(BackgroundCaptureService.isRunning)
    }

    @ReactMethod
    fun isBatteryOptimizationIgnored(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val powerManager = reactApplicationContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                promise.resolve(powerManager.isIgnoringBatteryOptimizations(reactApplicationContext.packageName))
            } else {
                promise.resolve(true)
            }
        } catch (e: Exception) {
            promise.reject("BATTERY_CHECK_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun requestIgnoreBatteryOptimization(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${reactApplicationContext.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactApplicationContext.startActivity(intent)
                promise.resolve(true)
            } else {
                promise.resolve(true)
            }
        } catch (e: Exception) {
            try {
                val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactApplicationContext.startActivity(fallbackIntent)
                promise.resolve(true)
            } catch (ex: Exception) {
                promise.reject("BATTERY_REQ_ERROR", ex.message, ex)
            }
        }
    }

    @ReactMethod
    fun isAppIconHidden(promise: Promise) {
        try {
            // Check SharedPreferences first (survives app kill from flag=0 below)
            val prefs = reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
            if (prefs.contains("app_icon_hidden")) {
                promise.resolve(prefs.getBoolean("app_icon_hidden", false))
                return
            }
            // Fallback: check component state directly
            val pm = reactApplicationContext.packageManager
            val componentName = ComponentName(reactApplicationContext, "com.silentsnap.MainActivityAlias")
            val state = pm.getComponentEnabledSetting(componentName)
            promise.resolve(state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        } catch (e: Exception) {
            promise.reject("ICON_STATE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun setAppIconHidden(hidden: Boolean, promise: Promise) {
        try {
            val pm = reactApplicationContext.packageManager
            val componentName = ComponentName(reactApplicationContext, "com.silentsnap.MainActivityAlias")
            val newState = if (hidden) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }

            // Persist state in SharedPreferences (survives the process kill when hiding)
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean("app_icon_hidden", hidden).apply()

            if (hidden) {
                // Resolve promise BEFORE the component change since flag=0 may kill the process
                promise.resolve(true)
                // Use flag 0 (not DONT_KILL_APP) to force Samsung One UI / OEM launchers
                // to immediately refresh the app drawer and remove the icon.
                // The app process may restart, but the user expects it to "disappear".
                pm.setComponentEnabledSetting(componentName, newState, 0)
            } else {
                // When restoring, keep DONT_KILL_APP so the app stays alive
                pm.setComponentEnabledSetting(componentName, newState, PackageManager.DONT_KILL_APP)
                promise.resolve(true)
            }
        } catch (e: Exception) {
            promise.reject("SET_ICON_STATE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun startRemoteServer(port: Double, promise: Promise) {
        try {
            val serverPort = if (port > 0) port.toInt() else 8080
            val url = RemoteHttpServer.start(reactApplicationContext, serverPort)
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean("remote_server_enabled", true).apply()
            promise.resolve(url)
        } catch (e: Exception) {
            promise.reject("START_SERVER_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopRemoteServer(promise: Promise) {
        try {
            RemoteHttpServer.stop()
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean("remote_server_enabled", false).apply()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("STOP_SERVER_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun isRemoteServerRunning(promise: Promise) {
        promise.resolve(RemoteHttpServer.isRunning)
    }

    @ReactMethod
    fun getRemoteServerUrl(promise: Promise) {
        promise.resolve(RemoteHttpServer.getServerUrl())
    }

    @ReactMethod
    fun getDeviceIpAddress(promise: Promise) {
        promise.resolve(RemoteHttpServer.getLocalIpAddress())
    }

    @ReactMethod
    fun copyToClipboard(text: String, promise: Promise) {
        try {
            val clipboard = reactApplicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("SilentSnap", text)
            clipboard.setPrimaryClip(clip)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("CLIPBOARD_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun setCloudConfig(url: String, enabled: Boolean, promise: Promise) {
        try {
            CloudSyncManager.setConfig(reactApplicationContext, url, enabled)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SET_CLOUD_CONFIG_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun getCloudServerUrl(promise: Promise) {
        promise.resolve(CloudSyncManager.getServerUrl(reactApplicationContext))
    }

    @ReactMethod
    fun isCloudSyncEnabled(promise: Promise) {
        promise.resolve(CloudSyncManager.isEnabled(reactApplicationContext))
    }

    @ReactMethod
    fun isCloudConnected(promise: Promise) {
        promise.resolve(CloudSyncManager.isConnected())
    }
}
