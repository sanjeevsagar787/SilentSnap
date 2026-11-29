package com.silentsnap

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Foreground-Only Live Camera Manager for SilentSnap.
 *
 * Uses Android Camera2 (front/back lens switching) and streams JPEG frames over WebSocket
 * strictly while SilentSnap's Activity is actively visible in the foreground and CAMERA
 * permission has been granted by the user. Leaving the foreground stops the camera immediately.
 */
object LiveCameraManager {
    private const val TAG = "LiveCameraManager"
    private const val MAX_DIM = 640
    private const val JPEG_QUALITY = 62
    private const val FRAME_INTERVAL_MS = 110L
    private const val HEARTBEAT_TIMEOUT_MS = 120_000L

    @Volatile var isAppInForeground: Boolean = false
        private set
    @Volatile var isStreaming: Boolean = false
        private set
    @Volatile var currentFacing: String = "back"
        private set
    @Volatile var lastError: String = ""
        private set

    @Volatile private var lastHeartbeatTime: Long = 0L
    @Volatile private var lastFrameSentAt: Long = 0L
    @Volatile private var isWsConnected: Boolean = false

    private var appContextRef: Context? = null
    private var currentServerUrl: String = ""
    private var okHttpClient: OkHttpClient? = null
    private var activeWebSocket: WebSocket? = null
    private var currentWsUrl: String = ""

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var sensorOrientation: Int = 90

    fun hasCameraPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    @Synchronized
    fun setForegroundState(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (!inForeground && isStreaming) {
            Log.i(TAG, "App left foreground — stopping foreground-only camera monitor")
            lastError = "Stopped automatically when app left foreground"
            stopLiveCamera()
        } else if (inForeground && lastError.contains("foreground", ignoreCase = true)) {
            lastError = ""
        }
    }

    private fun buildCameraWsUrl(serverUrl: String, deviceId: String): String {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        val wsBase = when {
            cleanUrl.startsWith("https://", ignoreCase = true) ->
                cleanUrl.replaceFirst("https://", "wss://", ignoreCase = true)
            cleanUrl.startsWith("http://", ignoreCase = true) ->
                cleanUrl.replaceFirst("http://", "ws://", ignoreCase = true)
            else -> "wss://$cleanUrl"
        }
        return "$wsBase/ws/camera/phone?deviceId=$deviceId"
    }

    @Synchronized
    fun startLiveCamera(context: Context, serverUrl: String, facing: String = currentFacing): Boolean {
        val appContext = context.applicationContext
        val targetFacing = if (facing.equals("front", ignoreCase = true)) "front" else "back"
        currentFacing = targetFacing

        if (!isAppInForeground) {
            lastError = "Camera monitor requires SilentSnap open in the foreground"
            Log.w(TAG, lastError)
            return false
        }
        if (!hasCameraPermission(appContext)) {
            lastError = "Camera permission not granted"
            Log.w(TAG, lastError)
            return false
        }
        if (serverUrl.isBlank()) {
            lastError = "Server URL is not configured"
            return false
        }

        lastError = ""
        lastHeartbeatTime = System.currentTimeMillis()

        val restartingSameConfig = isStreaming && currentServerUrl == serverUrl.trim().removeSuffix("/")
        appContextRef = appContext
        currentServerUrl = serverUrl.trim().removeSuffix("/")

        if (restartingSameConfig && cameraDevice != null) {
            keepLiveCameraAlive()
            return true
        }

        ensureCameraThread()
        val deviceId = CloudSyncManager.getDeviceId(appContext)
        currentWsUrl = buildCameraWsUrl(currentServerUrl, deviceId)
        ensureWebSocketConnected()

        isStreaming = true
        cameraHandler?.post {
            closeCameraResourcesOnly()
            openCameraInternal(appContext, currentFacing)
        }
        return true
    }

    @Synchronized
    fun switchCameraFacing(context: Context, serverUrl: String, facing: String? = null): Boolean {
        val nextFacing = when {
            facing.equals("front", ignoreCase = true) -> "front"
            facing.equals("back", ignoreCase = true) -> "back"
            else -> if (currentFacing == "front") "back" else "front"
        }
        currentFacing = nextFacing

        if (!isAppInForeground) {
            lastError = "Camera monitor requires SilentSnap open in the foreground"
            return false
        }
        if (!hasCameraPermission(context)) {
            lastError = "Camera permission not granted"
            return false
        }

        if (!isStreaming) {
            return startLiveCamera(context, serverUrl, nextFacing)
        }

        lastHeartbeatTime = System.currentTimeMillis()
        lastError = ""
        val appContext = context.applicationContext
        appContextRef = appContext
        cameraHandler?.post {
            closeCameraResourcesOnly()
            openCameraInternal(appContext, currentFacing)
        }
        return true
    }

    fun keepLiveCameraAlive() {
        lastHeartbeatTime = System.currentTimeMillis()
    }

    @Synchronized
    fun stopLiveCamera() {
        isStreaming = false
        try {
            cameraHandler?.post {
                closeCameraResourcesOnly()
            }
        } catch (_: Exception) {
            closeCameraResourcesOnly()
        }
        try {
            activeWebSocket?.close(1000, "Camera monitor stopped")
        } catch (_: Exception) {}
        activeWebSocket = null
        isWsConnected = false
    }

    private fun ensureCameraThread() {
        if (cameraThread == null || !cameraThread!!.isAlive) {
            cameraThread = HandlerThread("SilentSnap-Camera2").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
    }

    private fun ensureWebSocketConnected() {
        if (activeWebSocket != null && isWsConnected) return
        val client = okHttpClient ?: OkHttpClient.Builder()
            .pingInterval(10, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build().also { okHttpClient = it }

        try {
            val req = Request.Builder().url(currentWsUrl).build()
            activeWebSocket = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isWsConnected = true
                    Log.i(TAG, "✅ Live camera WebSocket connected: $currentWsUrl")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isWsConnected = false
                    Log.w(TAG, "⚠️ Live camera WebSocket failure: ${t.message}")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isWsConnected = false
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "WebSocket open failed", e)
        }
    }

    private fun selectCameraId(cm: CameraManager, facing: String): Pair<String?, Int> {
        val targetLens = if (facing == "front") {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        var fallbackId: String? = null
        var fallbackOrientation = 90
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            val lens = chars.get(CameraCharacteristics.LENS_FACING)
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            if (fallbackId == null) {
                fallbackId = id
                fallbackOrientation = orientation
            }
            if (lens == targetLens) {
                return Pair(id, orientation)
            }
        }
        return Pair(fallbackId, fallbackOrientation)
    }

    private fun choosePreviewSize(cm: CameraManager, cameraId: String): Size {
        val chars = cm.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
        if (sizes != null && sizes.isNotEmpty()) {
            val matching = sizes
                .filter { it.width <= MAX_DIM && it.height <= MAX_DIM && it.width >= 320 }
                .maxByOrNull { it.width * it.height }
            if (matching != null) return matching
            return sizes.minByOrNull { it.width * it.height } ?: Size(640, 480)
        }
        return Size(640, 480)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(context: Context, facing: String) {
        if (!isStreaming || !isAppInForeground || !hasCameraPermission(context)) {
            stopLiveCamera()
            return
        }

        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val (camId, orientation) = selectCameraId(cm, facing)
            if (camId == null) {
                lastError = "No camera hardware found on device"
                isStreaming = false
                return
            }
            sensorOrientation = orientation
            val size = choosePreviewSize(cm, camId)

            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ r ->
                var img: Image? = null
                try {
                    img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    if (!isStreaming || !isAppInForeground) {
                        stopLiveCamera()
                        return@setOnImageAvailableListener
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastHeartbeatTime > HEARTBEAT_TIMEOUT_MS) {
                        lastError = "Camera monitor idle timeout"
                        stopLiveCamera()
                        return@setOnImageAvailableListener
                    }
                    if (now - lastFrameSentAt < FRAME_INTERVAL_MS) return@setOnImageAvailableListener

                    val ws = activeWebSocket
                    if (ws == null || !isWsConnected) {
                        ensureWebSocketConnected()
                        return@setOnImageAvailableListener
                    }
                    if (ws.queueSize() > 150_000L) return@setOnImageAvailableListener

                    val jpegBytes = imageToOrientedJpeg(img, sensorOrientation, currentFacing == "front")
                    if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                        lastFrameSentAt = now
                        ws.send(jpegBytes.toByteString())
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Frame encode skipped: ${e.message}")
                } finally {
                    try { img?.close() } catch (_: Exception) {}
                }
            }, cameraHandler)
            imageReader = reader

            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isStreaming || !isAppInForeground) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    startPreviewSession(device, reader)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    isStreaming = false
                    lastError = "Camera disconnected by system"
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    isStreaming = false
                    lastError = "Camera error ($error)"
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            lastError = "Camera unavailable: ${e.message}"
            isStreaming = false
        } catch (e: Exception) {
            lastError = "Camera start failed: ${e.message}"
            isStreaming = false
        }
    }

    @Suppress("DEPRECATION")
    private fun startPreviewSession(device: CameraDevice, reader: ImageReader) {
        try {
            val surface = reader.surface
            val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!isStreaming || !isAppInForeground) {
                        try { session.close() } catch (_: Exception) {}
                        return
                    }
                    captureSession = session
                    try {
                        session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                    } catch (e: Exception) {
                        lastError = "Camera capture session failed: ${e.message}"
                        stopLiveCamera()
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    lastError = "Camera preview configuration failed"
                    stopLiveCamera()
                }
            }, cameraHandler)
        } catch (e: Exception) {
            lastError = "Camera preview init failed: ${e.message}"
            stopLiveCamera()
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val nv21 = ByteArray(width * height * 3 / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        for (row in 0 until height) {
            val rowOffset = row * yRowStride
            if (yPixelStride == 1) {
                yBuffer.position(rowOffset)
                yBuffer.get(nv21, pos, width)
                pos += width
            } else {
                for (col in 0 until width) {
                    nv21[pos++] = yBuffer.get(rowOffset + col * yPixelStride)
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        for (row in 0 until chromaHeight) {
            val uRowOffset = row * uRowStride
            val vRowOffset = row * vRowStride
            for (col in 0 until chromaWidth) {
                nv21[pos++] = vBuffer.get(vRowOffset + col * vPixelStride)
                nv21[pos++] = uBuffer.get(uRowOffset + col * uPixelStride)
            }
        }
        return nv21
    }

    private fun imageToOrientedJpeg(image: Image, orientationDeg: Int, isFront: Boolean): ByteArray? {
        val nv21 = yuv420ToNv21(image)
        val rawBaos = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 72, rawBaos)
        val rawBytes = rawBaos.toByteArray()

        if (orientationDeg == 0 && !isFront) {
            return rawBytes
        }

        val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        val matrix = Matrix().apply {
            if (orientationDeg != 0) postRotate(orientationDeg.toFloat())
            if (isFront) postScale(-1f, 1f)
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()

        val out = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        rotated.recycle()
        return out.toByteArray()
    }

    private fun closeCameraResourcesOnly() {
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {}
        try {
            captureSession?.close()
        } catch (_: Exception) {}
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {}
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null
    }
}

