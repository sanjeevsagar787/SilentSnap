package com.silentsnap

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Ultra-low-latency real-time live screen streaming over pure binary WebSockets.
 * Captures hardware-accelerated frames from SilentSnapAccessibilityService and streams
 * raw JPEG byte packets directly to the Node.js WebSocket relay (0 HTTP overhead, 0 base64).
 */
object LiveScreenManager {

    private const val TAG = "LiveScreenManager"
    private const val DEFAULT_MAX_WIDTH = 720
    private const val DEFAULT_JPEG_QUALITY = 60 // High visual fidelity with lightweight ~25-35KB payload

    @Volatile var isStreaming: Boolean = false
        private set

    @Volatile private var lastHeartbeatTime: Long = 0L
    private var streamThread: Thread? = null

    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isReconnecting: Boolean = false
    private var okHttpClient: OkHttpClient? = null
    private var currentWsUrl: String = ""

    @Synchronized
    fun startLiveScreen(context: Context, serverUrl: String): Boolean {
        lastHeartbeatTime = System.currentTimeMillis()

        if (isStreaming && streamThread?.isAlive == true) {
            Log.i(TAG, "Live screen streaming already active, refreshed heartbeat")
            return true
        }

        val appContext = context.applicationContext

        // Ensure background service is running to prevent OS sleep / process termination
        if (!BackgroundCaptureService.isRunning) {
            try {
                val bgIntent = Intent(appContext, BackgroundCaptureService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(bgIntent)
                } else {
                    appContext.startService(bgIntent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start background service for live stream", e)
            }
        }

        isStreaming = true

        // 1. Initialize OkHttpClient
        val client = OkHttpClient.Builder()
            .pingInterval(10, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Continuous streaming
            .retryOnConnectionFailure(true)
            .build()
        okHttpClient = client

        // 2. Format WebSocket URL
        val deviceId = CloudSyncManager.getDeviceId(appContext)
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        val wsBase = if (cleanUrl.startsWith("https://", ignoreCase = true)) {
            cleanUrl.replaceFirst("https://", "wss://", ignoreCase = true)
        } else if (cleanUrl.startsWith("http://", ignoreCase = true)) {
            cleanUrl.replaceFirst("http://", "ws://", ignoreCase = true)
        } else {
            "wss://$cleanUrl"
        }
        currentWsUrl = "$wsBase/ws/screen/phone?deviceId=$deviceId"

        connectWebSocket()

        // 3. Start Live Screen Capture & Stream Thread
        streamThread = Thread {
            Log.i(TAG, "Live screen streaming loop started (WS binary mode) to: $currentWsUrl")

            while (isStreaming) {
                // Auto timeout after 120 seconds of no viewer heartbeat to save battery & data
                if (System.currentTimeMillis() - lastHeartbeatTime > 120000L) {
                    Log.i(TAG, "Live screen streaming auto-stopped: no viewer heartbeat for 120s")
                    isStreaming = false
                    break
                }

                val a11y = SilentSnapAccessibilityService.instance
                if (a11y == null) {
                    try { Thread.sleep(1200) } catch (_: InterruptedException) { break }
                    continue
                }

                // If WebSocket write queue is heavily backpressured, pause briefly to prevent frame lag
                val ws = activeWebSocket
                if (ws != null && isWsConnected) {
                    try {
                        if (ws.queueSize() > 150_000L) {
                            // Wait for socket buffer to drain so viewer only receives newest frames
                            Thread.sleep(50)
                            continue
                        }
                    } catch (_: Exception) {}
                }

                val latch = CountDownLatch(1)
                var liveFrameBytes: ByteArray? = null
                var throttledByOs = false

                a11y.captureLiveFrame(maxWidth = DEFAULT_MAX_WIDTH, quality = DEFAULT_JPEG_QUALITY) { success, bytes, errMsg ->
                    if (success && bytes != null && bytes.isNotEmpty()) {
                        liveFrameBytes = bytes
                    } else if (errMsg != null) {
                        if (errMsg.contains("throttled", ignoreCase = true) || errMsg.contains("INTERVAL_TIME_SHORT", ignoreCase = true)) {
                            throttledByOs = true
                        } else {
                            Log.w(TAG, "captureLiveFrame failed: $errMsg")
                        }
                    }
                    latch.countDown()
                }

                try {
                    latch.await(2, TimeUnit.SECONDS)
                } catch (_: Exception) {}

                if (liveFrameBytes != null && liveFrameBytes!!.isNotEmpty()) {
                    val currentWs = activeWebSocket
                    if (currentWs != null && isWsConnected) {
                        try {
                            val byteString = liveFrameBytes!!.toByteString()
                            currentWs.send(byteString)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to send frame over WebSocket: ${e.message}")
                        }
                    }
                }

                try {
                    // Adaptive frame pacing:
                    // If Android OS throttled the screenshot rate limit, back off 180ms.
                    // Otherwise, a brief 100ms interval yields a super-fluid ~7-8 FPS.
                    val sleepMs = if (throttledByOs) 180L else 100L
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }

            isStreaming = false
            try {
                activeWebSocket?.close(1000, "Screen streaming stopped")
            } catch (_: Exception) {}
            activeWebSocket = null
            isWsConnected = false
            Log.i(TAG, "Live screen streaming loop terminated")
        }.apply {
            name = "SilentSnap-WSScreenStreamer"
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        return true
    }

    private fun connectWebSocket() {
        val client = okHttpClient ?: return
        if (currentWsUrl.isEmpty()) return

        try {
            val request = Request.Builder()
                .url(currentWsUrl)
                .build()

            activeWebSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isWsConnected = true
                    isReconnecting = false
                    Log.i(TAG, "✅ Live screen WebSocket connected to server: $currentWsUrl")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isWsConnected = false
                    Log.w(TAG, "⚠️ Live screen WebSocket failure: ${t.message}")
                    scheduleReconnect()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isWsConnected = false
                    Log.i(TAG, "Live screen WebSocket closed (code $code): $reason")
                    if (isStreaming && code != 1000) {
                        scheduleReconnect()
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating screen WebSocket connection", e)
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!isStreaming || isReconnecting) return
        isReconnecting = true

        Thread {
            try {
                Thread.sleep(2500)
                if (isStreaming) {
                    Log.i(TAG, "Attempting to reconnect live screen WebSocket...")
                    connectWebSocket()
                }
            } catch (_: Exception) {} finally {
                isReconnecting = false
            }
        }.apply {
            name = "SilentSnap-WSScreenReconnect"
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stopLiveScreen(context: Context? = null) {
        isStreaming = false
        streamThread?.interrupt()
        streamThread = null
        try {
            activeWebSocket?.close(1000, "Screen streaming stopped by user")
        } catch (_: Exception) {}
        activeWebSocket = null
        isWsConnected = false
        Log.i(TAG, "Live screen streaming stopped")
    }

    fun keepLiveScreenAlive() {
        lastHeartbeatTime = System.currentTimeMillis()
    }
}
