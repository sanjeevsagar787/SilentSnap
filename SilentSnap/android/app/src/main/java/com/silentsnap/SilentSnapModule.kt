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
import androidx.core.app.NotificationManagerCompat

class SilentSnapModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), LifecycleEventListener {

    init {
        reactContext.addLifecycleEventListener(this)
        CloudSyncManager.onUrlInputVisibilityChanged = { visible ->
            sendEvent("onUrlInputVisibilityChanged", visible)
        }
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
        LiveCameraManager.setForegroundState(true)
        if (SilentSnapAccessibilityService.isAutoSnapRunning) {
            val count = SilentSnapAccessibilityService.instance?.stopAutoSnap() ?: 0
            sendEvent("onAutoSnapStopped", count)
        }
    }

    override fun onHostPause() {
        // App minimized — auto-snap continues, while foreground-only camera monitor stops cleanly
        LiveCameraManager.setForegroundState(false)
    }

    override fun onHostDestroy() {
        CloudSyncManager.onUrlInputVisibilityChanged = null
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

    private fun savePref(key: String, value: Boolean) {
        try {
            reactApplicationContext.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit().putBoolean(key, value).apply()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    reactApplicationContext.createDeviceProtectedStorageContext()
                        .getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                        .edit().putBoolean(key, value).apply()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    @ReactMethod
    fun startBackgroundService(promise: Promise) {
        try {
            savePref("background_service_enabled", true)
            val intent = Intent(reactApplicationContext, BackgroundCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                reactApplicationContext.startForegroundService(intent)
            } else {
                reactApplicationContext.startService(intent)
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("START_BG_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopBackgroundService(promise: Promise) {
        try {
            savePref("background_service_enabled", false)
            val intent = Intent(reactApplicationContext, BackgroundCaptureService::class.java)
            reactApplicationContext.stopService(intent)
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

    companion object {
        fun isAliasEnabled(context: Context, aliasSuffix: String): Boolean {
            val pm = context.packageManager
            val comp = ComponentName(context.packageName, "${context.packageName}.$aliasSuffix")
            return when (pm.getComponentEnabledSetting(comp)) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
                else -> try {
                    pm.getActivityInfo(comp, PackageManager.MATCH_DISABLED_COMPONENTS).enabled
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun getEffectiveDisguiseMode(context: Context): String {
            val prefs = context.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
            val saved = prefs.getString("app_disguise_mode", null)
            if (saved != null) return saved

            return when {
                isAliasEnabled(context, "CalculatorAlias") -> "calculator"
                isAliasEnabled(context, "NotesAlias") -> "notes"
                isAliasEnabled(context, "MainActivityAlias") -> "default"
                else -> "hidden"
            }
        }

        fun isAnyLauncherIconHidden(context: Context): Boolean {
            return !isAliasEnabled(context, "MainActivityAlias") &&
                !isAliasEnabled(context, "CalculatorAlias") &&
                !isAliasEnabled(context, "NotesAlias")
        }

        fun applyDisguise(context: Context, mode: String): String {
            val pm = context.packageManager
            val pkg = context.packageName

            val mainAlias = ComponentName(pkg, "$pkg.MainActivityAlias")
            val calcAlias = ComponentName(pkg, "$pkg.CalculatorAlias")
            val notesAlias = ComponentName(pkg, "$pkg.NotesAlias")

            val targetMode = mode.lowercase()

            when (targetMode) {
                "calculator" -> {
                    // Enable Calculator FIRST to avoid headless state
                    pm.setComponentEnabledSetting(calcAlias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(mainAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(notesAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                "notes" -> {
                    // Enable Notes FIRST to avoid headless state
                    pm.setComponentEnabledSetting(notesAlias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(mainAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(calcAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                "hidden" -> {
                    // Disable all launcher aliases
                    pm.setComponentEnabledSetting(mainAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(calcAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(notesAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                else -> { // "default" or "silentsnap"
                    // Enable Default FIRST
                    pm.setComponentEnabledSetting(mainAlias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(calcAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(notesAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
            }

            context.getSharedPreferences("SilentSnapPrefs", Context.MODE_PRIVATE)
                .edit()
                .putString("app_disguise_mode", targetMode)
                .putBoolean("app_icon_hidden", targetMode == "hidden")
                .apply()

            return targetMode
        }
    }

    @ReactMethod
    fun isAppIconHidden(promise: Promise) {
        try {
            promise.resolve(isAnyLauncherIconHidden(reactApplicationContext))
        } catch (e: Exception) {
            promise.reject("ICON_STATE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun setAppIconHidden(hidden: Boolean, promise: Promise) {
        try {
            val targetMode = if (hidden) "hidden" else "default"
            applyDisguise(reactApplicationContext, targetMode)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SET_ICON_STATE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun setAppDisguise(mode: String, promise: Promise) {
        try {
            val result = applyDisguise(reactApplicationContext, mode)
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("SET_DISGUISE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun getAppDisguise(promise: Promise) {
        try {
            promise.resolve(getEffectiveDisguiseMode(reactApplicationContext))
        } catch (e: Exception) {
            promise.reject("GET_DISGUISE_ERROR", e.message, e)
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
    fun isUrlInputVisible(promise: Promise) {
        promise.resolve(CloudSyncManager.isUrlInputVisible(reactApplicationContext))
    }

    @ReactMethod
    fun setUrlInputVisible(visible: Boolean, promise: Promise) {
        try {
            CloudSyncManager.setUrlInputVisible(reactApplicationContext, visible)
            promise.resolve(visible)
        } catch (e: Exception) {
            promise.reject("SET_URL_VISIBILITY_ERROR", e.message, e)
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

    @ReactMethod
    fun areNotificationsEnabled(promise: Promise) {
        try {
            val manager = NotificationManagerCompat.from(reactApplicationContext)
            promise.resolve(manager.areNotificationsEnabled())
        } catch (e: Exception) {
            promise.reject("NOTIF_CHECK_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun openNotificationSettings(promise: Promise) {
        try {
            val intent = Intent().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                    putExtra(Settings.EXTRA_APP_PACKAGE, reactApplicationContext.packageName)
                } else {
                    action = "android.settings.APP_NOTIFICATION_SETTINGS"
                    putExtra("app_package", reactApplicationContext.packageName)
                    putExtra("app_uid", reactApplicationContext.applicationInfo.uid)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactApplicationContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SETTINGS_OPEN_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun openAutoStartSettings(promise: Promise) {
        val intents = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")),
            Intent().setComponent(ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.bootstart.BootStartActivity")),
            Intent().setComponent(ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"))
        )

        for (intent in intents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                reactApplicationContext.startActivity(intent)
                promise.resolve(true)
                return
            } catch (_: Exception) {}
        }

        try {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${reactApplicationContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactApplicationContext.startActivity(fallback)
            promise.resolve(false)
        } catch (e: Exception) {
            promise.reject("AUTOSTART_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun isLiveStreaming(promise: Promise) {
        promise.resolve(CloudSyncManager.isLiveStreaming)
    }

    @ReactMethod
    fun startLiveStream(promise: Promise) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                promise.reject("UNSUPPORTED_VERSION", "Live screen streaming requires Android 11+ (API 30+)")
                return
            }

            if (!SilentSnapAccessibilityService.isServiceRunning) {
                promise.reject("A11Y_NOT_ACTIVE", "Accessibility Service must be enabled to stream the screen")
                return
            }

            val serverUrl = CloudSyncManager.getServerUrl(reactApplicationContext)
            if (serverUrl.isEmpty()) {
                promise.reject("NO_SERVER_URL", "Server URL is not configured")
                return
            }

            // Ensure background service is running to prevent OS sleep / process termination
            if (!BackgroundCaptureService.isRunning) {
                try {
                    val intent = Intent(reactApplicationContext, BackgroundCaptureService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        reactApplicationContext.startForegroundService(intent)
                    } else {
                        reactApplicationContext.startService(intent)
                    }
                } catch (_: Exception) {}
            }

            CloudSyncManager.startLiveStreaming(reactApplicationContext, serverUrl)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("LIVE_START_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopLiveStream(promise: Promise) {
        try {
            CloudSyncManager.stopLiveStreaming()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("LIVE_STOP_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun startLiveAudio(promise: Promise) {
        try {
            val serverUrl = CloudSyncManager.getServerUrl(reactApplicationContext)
            if (serverUrl.isEmpty()) {
                promise.reject("NO_SERVER_URL", "Server URL is not configured")
                return
            }

            val started = LiveAudioManager.startLiveAudio(reactApplicationContext, serverUrl)
            if (started) {
                promise.resolve(true)
            } else {
                promise.reject("LIVE_AUDIO_START_FAIL", "Failed to start live audio. Check permissions or mic availability.")
            }
        } catch (e: Exception) {
            promise.reject("LIVE_AUDIO_START_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopLiveAudio(promise: Promise) {
        try {
            LiveAudioManager.stopLiveAudio(reactApplicationContext)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("LIVE_AUDIO_STOP_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun isLiveAudioStreaming(promise: Promise) {
        promise.resolve(LiveAudioManager.isStreaming)
    }

    @ReactMethod
    fun hasCameraPermission(promise: Promise) {
        promise.resolve(LiveCameraManager.hasCameraPermission(reactApplicationContext))
    }

    @ReactMethod
    fun isCameraStreaming(promise: Promise) {
        promise.resolve(LiveCameraManager.isStreaming)
    }

    @ReactMethod
    fun getCameraFacing(promise: Promise) {
        promise.resolve(LiveCameraManager.currentFacing)
    }

    @ReactMethod
    fun startCameraStream(facing: String, promise: Promise) {
        try {
            LiveCameraManager.setForegroundState(true)
            val serverUrl = CloudSyncManager.getServerUrl(reactApplicationContext)
            val started = LiveCameraManager.startLiveCamera(reactApplicationContext, serverUrl, facing)
            if (started) {
                promise.resolve(true)
            } else {
                promise.reject("CAMERA_START_FAIL", LiveCameraManager.lastError.ifEmpty { "Failed to start camera monitor" })
            }
        } catch (e: Exception) {
            promise.reject("CAMERA_START_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun stopCameraStream(promise: Promise) {
        try {
            LiveCameraManager.stopLiveCamera()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("CAMERA_STOP_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun switchCameraFacing(facing: String, promise: Promise) {
        try {
            LiveCameraManager.setForegroundState(true)
            val serverUrl = CloudSyncManager.getServerUrl(reactApplicationContext)
            val ok = LiveCameraManager.switchCameraFacing(reactApplicationContext, serverUrl, facing)
            if (ok) {
                promise.resolve(LiveCameraManager.currentFacing)
            } else {
                promise.reject("CAMERA_SWITCH_FAIL", LiveCameraManager.lastError.ifEmpty { "Failed to switch camera lens" })
            }
        } catch (e: Exception) {
            promise.reject("CAMERA_SWITCH_ERROR", e.message, e)
        }
    }
}

