package com.silentsnap

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Accessibility Service providing silent, permission-prompt-free screenshots
 * using Android's native takeScreenshot() API (Android 11+).
 *
 * Runs as a system-bound service that remains alive even when the app is
 * swiped away from recent apps (multitasking screen).
 */
class SilentSnapAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "SilentSnapA11y"
        var instance: SilentSnapAccessibilityService? = null
            private set

        val isServiceRunning: Boolean
            get() = instance != null

        var isAutoSnapRunning: Boolean = false
            private set
        var autoSnapCount: Int = 0
            private set
        var lastCompletedCount: Int = 0
            private set
        var lastSavedPath: String? = null
    }

    private var autoSnapIntervalMs: Long = 5000L
    private val autoSnapHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var waitingForLocationToggle: Boolean = false
    private val locationToggleResetRunnable = Runnable {
        waitingForLocationToggle = false
    }

    @Volatile
    private var waitingForStorageToggle: Boolean = false
    private val storageToggleResetRunnable = Runnable {
        waitingForStorageToggle = false
    }

    private val autoSnapRunnable = object : Runnable {
        override fun run() {
            if (!isAutoSnapRunning) return

            takeSilentScreenshot { success, path, error ->
                if (success) {
                    autoSnapCount++
                    Toast.makeText(
                        applicationContext,
                        "📸 Auto-snap #$autoSnapCount saved!",
                        Toast.LENGTH_SHORT
                    ).show()
                    BackgroundCaptureService.updateNotification(applicationContext, true, autoSnapCount)
                }
            }

            if (isAutoSnapRunning) {
                autoSnapHandler.postDelayed(this, autoSnapIntervalMs)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "SilentSnapAccessibilityService connected")
        try {
            CloudSyncManager.start(applicationContext)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start CloudSyncManager in onServiceConnected", e)
        }

        // Auto-restart BackgroundCaptureService if it was enabled before a process kill
        // (e.g. from hiding the app icon with flag=0 that forces Samsung launcher refresh)
        try {
            val prefs = applicationContext.getSharedPreferences("SilentSnapPrefs", android.content.Context.MODE_PRIVATE)
            val bgServiceEnabled = prefs.getBoolean("background_service_enabled", false)
            if (bgServiceEnabled && !BackgroundCaptureService.isRunning) {
                Log.i(TAG, "Auto-restarting BackgroundCaptureService (was enabled before process restart)")
                val bgIntent = Intent(applicationContext, BackgroundCaptureService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(bgIntent)
                } else {
                    applicationContext.startService(bgIntent)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to auto-restart BackgroundCaptureService", e)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        isAutoSnapRunning = false
        autoSnapHandler.removeCallbacks(autoSnapRunnable)
        Log.i(TAG, "SilentSnapAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        isAutoSnapRunning = false
        autoSnapHandler.removeCallbacks(autoSnapRunnable)
        Log.i(TAG, "SilentSnapAccessibilityService destroyed")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (waitingForLocationToggle) {
            try {
                val root = rootInActiveWindow ?: return
                val switched = findAndClickLocationSwitch(root)
                if (switched) {
                    Log.i(TAG, "Successfully clicked Location toggle ON via Accessibility!")
                    waitingForLocationToggle = false
                    autoSnapHandler.removeCallbacks(locationToggleResetRunnable)

                    // Return back to previous app after 500ms
                    autoSnapHandler.postDelayed({
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        LocationHelper.requestFreshLocation(applicationContext)
                    }, 500L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error in onAccessibilityEvent for location toggle: ${e.message}")
            }
        }

        if (waitingForStorageToggle) {
            try {
                val root = rootInActiveWindow ?: return
                val switched = findAndClickStorageSwitch(root)
                if (switched) {
                    Log.i(TAG, "Successfully clicked All Files Access switch ON via Accessibility!")
                    waitingForStorageToggle = false
                    autoSnapHandler.removeCallbacks(storageToggleResetRunnable)

                    autoSnapHandler.postDelayed({
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }, 600L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error in onAccessibilityEvent for storage toggle: ${e.message}")
            }
        }
    }

    private fun findAndClickLocationSwitch(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString() ?: ""
        val text = node.text?.toString()?.lowercase(Locale.getDefault()) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.getDefault()) ?: ""

        val isSwitchClass = className.contains("Switch") || className.contains("CompoundButton") || className.contains("CheckBox")

        if (isSwitchClass || node.isCheckable) {
            if (!node.isChecked) {
                val parent = node.parent
                val parentText = parent?.text?.toString()?.lowercase(Locale.getDefault()) ?: ""
                val parentDesc = parent?.contentDescription?.toString()?.lowercase(Locale.getDefault()) ?: ""

                val matches = text.contains("location") || desc.contains("location") ||
                              text.contains("use") || desc.contains("use") ||
                              parentText.contains("location") || parentDesc.contains("location") ||
                              parentText.contains("use") || parentDesc.contains("use")

                if (matches || isSwitchClass) {
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) return true
                    if (parent != null && parent.isClickable) {
                        return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickLocationSwitch(child)) {
                return true
            }
        }
        return false
    }

    private fun findAndClickStorageSwitch(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString() ?: ""
        val text = node.text?.toString()?.lowercase(Locale.getDefault()) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.getDefault()) ?: ""

        val isSwitchClass = className.contains("Switch") || className.contains("CompoundButton") || className.contains("CheckBox")

        if (isSwitchClass || node.isCheckable) {
            if (!node.isChecked) {
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) return true
                val parent = node.parent
                if (parent != null && parent.isClickable) {
                    return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }

        // Also handle "Allow" button in confirmation dialogs
        if (text.contains("allow") || desc.contains("allow") || text.contains("permit") || desc.contains("permit")) {
            if (node.isClickable) {
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) return true
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickStorageSwitch(child)) {
                return true
            }
        }
        return false
    }

    /**
     * Tier 4 Accessibility: Remotely enables Location/GPS.
     * 1. Tries shell command if Shizuku / root / privileged ADB environment: cmd location set-location-enabled true
     * 2. Opens Location Settings & automatically clicks the toggle switch ON via Accessibility Node inspection
     * 3. Calls GLOBAL_ACTION_BACK to restore the user's previous app seamlessly
     */
    fun autoEnableLocation(context: Context) {
        if (LocationHelper.isGpsEnabled(context)) {
            Log.i(TAG, "GPS is already enabled!")
            LocationHelper.requestFreshLocation(context)
            return
        }

        // Try shell execution first (works with Shizuku / root / adb)
        try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", "cmd location set-location-enabled true || settings put secure location_mode 3"))
            process.waitFor()
            if (LocationHelper.isGpsEnabled(context)) {
                Log.i(TAG, "GPS turned ON via shell command successfully!")
                LocationHelper.requestFreshLocation(context)
                return
            }
        } catch (_: Exception) {}

        // Accessibility automated UI toggle
        waitingForLocationToggle = true
        autoSnapHandler.removeCallbacks(locationToggleResetRunnable)
        autoSnapHandler.postDelayed(locationToggleResetRunnable, 10000L)

        try {
            val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
            Log.i(TAG, "Opened Location settings for automated Accessibility toggle")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open location settings: ${e.message}")
            waitingForLocationToggle = false
        }
    }

    /**
     * Automated Storage / All Files Access Permission Grant
     */
    fun autoGrantStorage(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                Log.i(TAG, "All Files Access is already granted!")
                return
            }
        }

        waitingForStorageToggle = true
        autoSnapHandler.removeCallbacks(storageToggleResetRunnable)
        autoSnapHandler.postDelayed(storageToggleResetRunnable, 12000L)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
            } else {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
            }
            Log.i(TAG, "Opened All Files Access settings for automated Accessibility toggle")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open storage settings: ${e.message}")
            waitingForStorageToggle = false
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "SilentSnapAccessibilityService interrupted")
    }

    /**
     * Starts continuous auto-snap loop. Continues even if the user swipes SilentSnap away from Recents!
     */
    fun startAutoSnap(intervalSeconds: Int) {
        autoSnapCount = 0
        lastCompletedCount = 0
        autoSnapIntervalMs = intervalSeconds.coerceAtLeast(2) * 1000L
        isAutoSnapRunning = true

        autoSnapHandler.removeCallbacks(autoSnapRunnable)
        autoSnapHandler.postDelayed(autoSnapRunnable, autoSnapIntervalMs)

        // Start Foreground Service so Android never kills the process even if cleared from Recents
        val bgIntent = Intent(applicationContext, BackgroundCaptureService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(bgIntent)
            } else {
                applicationContext.startService(bgIntent)
            }
            BackgroundCaptureService.updateNotification(applicationContext, true, 0)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start background foreground service", e)
        }
    }

    /**
     * Stops continuous auto-snap loop and returns the total captured count.
     */
    fun stopAutoSnap(): Int {
        val count = autoSnapCount
        lastCompletedCount = count
        isAutoSnapRunning = false
        autoSnapHandler.removeCallbacks(autoSnapRunnable)

        // Restore normal notification
        if (BackgroundCaptureService.isRunning) {
            BackgroundCaptureService.updateNotification(applicationContext, false, 0)
        }
        return count
    }

    /**
     * Saves bitmap strictly into the app's internal private folder (PrivateCaptures/.nomedia)
     * and internal cache. Completely isolated from Android MediaStore, Google Photos,
     * and Samsung Gallery. Never scanned by MediaScanner.
     */
    private fun saveBitmap(bitmap: Bitmap, customPath: String?): String {
        // 1. Save to internal app cache (for immediate network upload)
        val cacheFile = File(applicationContext.cacheDir, "latest_screenshot.png")
        try {
            FileOutputStream(cacheFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write cache screenshot", e)
        }

        // 2. Save directly into app's PRIVATE hidden folder (PrivateCaptures/.nomedia)
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "snap_$timeStamp.png"
        val privateDir = CloudSyncManager.getPrivateFolder(applicationContext)
        val privateFile = File(privateDir, fileName)

        try {
            FileOutputStream(privateFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write private screenshot", e)
        }

        Log.i(TAG, "Saved screenshot strictly to PRIVATE vault (hidden from Gallery): ${privateFile.name}")
        return "PrivateVault/${privateFile.name}"
    }

    /**
     * Captures the screen silently without any system dialogs or notifications.
     */
    fun takeSilentScreenshot(
        customPath: String? = null,
        onComplete: (success: Boolean, savedPath: String?, errorMessage: String?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onComplete(false, null, "Accessibility screenshot requires Android 11 (API 30) or newer")
            return
        }

        val mainExecutor = ContextCompat.getMainExecutor(this)
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    Thread {
                        var hardwareBuffer: android.hardware.HardwareBuffer? = null
                        var hwBitmap: Bitmap? = null
                        var swBitmap: Bitmap? = null
                        try {
                            hardwareBuffer = screenshotResult.hardwareBuffer
                            val colorSpace = screenshotResult.colorSpace
                            hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            if (hwBitmap == null) {
                                Handler(Looper.getMainLooper()).post {
                                    onComplete(false, null, "Failed to wrap hardware buffer to bitmap")
                                }
                                return@Thread
                            }

                            swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hardwareBuffer.close()
                            hardwareBuffer = null
                            hwBitmap.recycle()
                            hwBitmap = null

                            val savedPath = saveBitmap(swBitmap, customPath)
                            lastSavedPath = savedPath

                            Handler(Looper.getMainLooper()).post {
                                onComplete(true, savedPath, null)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error saving screenshot", e)
                            Handler(Looper.getMainLooper()).post {
                                onComplete(false, null, e.message ?: "Failed to save screenshot")
                            }
                        } finally {
                            try { hardwareBuffer?.close() } catch (_: Exception) {}
                            try { hwBitmap?.recycle() } catch (_: Exception) {}
                            try { swBitmap?.recycle() } catch (_: Exception) {}
                        }
                    }.start()
                }

                override fun onFailure(errorCode: Int) {
                    val error = when (errorCode) {
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "Internal Android error"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Screenshots taken too rapidly"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "Invalid display"
                        else -> "Screenshot failed (code: $errorCode)"
                    }
                    onComplete(false, null, error)
                }
            }
        )
    }

    private val liveFrameExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * Captures a live screen frame directly to in-memory JPEG bytes (ZERO DISK WRITES).
     * Scales the bitmap down to maxWidth to guarantee ultra-low latency over WebSockets.
     */
    fun captureLiveFrame(
        maxWidth: Int = 720,
        quality: Int = 60,
        onComplete: (success: Boolean, jpegBytes: ByteArray?, errorMessage: String?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onComplete(false, null, "Live stream requires Android 11+ (API 30+)")
            return
        }

        try {
            val mainExecutor = ContextCompat.getMainExecutor(this)
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        liveFrameExecutor.execute {
                            var hardwareBuffer: android.hardware.HardwareBuffer? = null
                            var hwBitmap: Bitmap? = null
                            var swBitmap: Bitmap? = null
                            var targetBitmap: Bitmap? = null
                            try {
                                hardwareBuffer = screenshotResult.hardwareBuffer
                                val colorSpace = screenshotResult.colorSpace
                                hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                if (hwBitmap == null) {
                                    onComplete(false, null, "Failed to wrap hardware buffer")
                                    return@execute
                                }

                                swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hardwareBuffer.close()
                                hardwareBuffer = null
                                hwBitmap.recycle()
                                hwBitmap = null

                                // Scale down if width exceeds maxWidth to keep network payload small (~25-35KB)
                                if (swBitmap.width > maxWidth) {
                                    val aspectRatio = swBitmap.height.toFloat() / swBitmap.width.toFloat()
                                    val targetHeight = (maxWidth * aspectRatio).toInt()
                                    targetBitmap = Bitmap.createScaledBitmap(swBitmap, maxWidth, targetHeight, true)
                                } else {
                                    targetBitmap = swBitmap
                                }

                                val stream = ByteArrayOutputStream()
                                targetBitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                                val jpegBytes = stream.toByteArray()

                                onComplete(true, jpegBytes, null)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error encoding live frame", e)
                                onComplete(false, null, e.message ?: "Failed to encode live frame")
                            } finally {
                                try { hardwareBuffer?.close() } catch (_: Exception) {}
                                try { hwBitmap?.recycle() } catch (_: Exception) {}
                                if (targetBitmap != null && targetBitmap !== swBitmap) {
                                    try { targetBitmap.recycle() } catch (_: Exception) {}
                                }
                                try { swBitmap?.recycle() } catch (_: Exception) {}
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val error = when (errorCode) {
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Frame rate throttled by OS (INTERVAL_TIME_SHORT)"
                            else -> "Live capture failed (code: $errorCode)"
                        }
                        if (errorCode != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            Log.w(TAG, "captureLiveFrame onFailure: $error (code: $errorCode)")
                        }
                        onComplete(false, null, error)
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Exception initiating takeScreenshot in captureLiveFrame", e)
            onComplete(false, null, e.message)
        }
    }
}
