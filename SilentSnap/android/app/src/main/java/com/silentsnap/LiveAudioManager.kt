package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/**
 * Ultra-low-latency, glitch-free real-time live microphone streaming over WebSockets.
 * Streams raw binary PCM (16kHz 16-bit Mono) directly to the Node.js backend.
 * Uses VOICE_RECOGNITION audio source to bypass phone hardware AGC/silence-gating,
 * preventing speech from breaking or chopping.
 */
object LiveAudioManager {

    private const val TAG = "LiveAudioManager"
    const val SAMPLE_RATE = 16000
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

    // 1024 samples = 2048 bytes = 64ms per audio packet
    // 1024 is a power-of-2 matching Android Audio HAL DMA buffer periods
    private const val CHUNK_SIZE_BYTES = 2048

    @Volatile var isStreaming: Boolean = false
        private set

    @Volatile private var lastHeartbeatTime: Long = 0L
    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null

    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isReconnecting: Boolean = false
    private var okHttpClient: OkHttpClient? = null
    private var currentWsUrl: String = ""

    @Synchronized
    fun startLiveAudio(context: Context, serverUrl: String): Boolean {
        lastHeartbeatTime = System.currentTimeMillis()

        if (isStreaming && recordThread?.isAlive == true) {
            Log.i(TAG, "Live audio streaming already active, refreshed heartbeat")
            return true
        }

        val appContext = context.applicationContext
        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            Log.w(TAG, "Cannot start live audio: RECORD_AUDIO permission not granted")
            return false
        }

        if (MeetingVoiceManager.isRecording) {
            Log.w(TAG, "Cannot start live audio: MeetingVoiceManager is currently recording audio")
            return false
        }

        isStreaming = true

        // Ensure dedicated foreground service with microphone type + WakeLock is running
        LiveAudioStreamingService.start(appContext)

        // 1. Initialize OkHttpClient
        val client = OkHttpClient.Builder()
            .pingInterval(10, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // continuous live stream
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
        currentWsUrl = "$wsBase/ws/audio/phone?deviceId=$deviceId"

        connectWebSocket()

        // 3. Start Audio Recording Thread (Producer -> WebSocket Direct Pipe)
        recordThread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            Log.i(TAG, "Live audio record thread started at URGENT_AUDIO priority")
            var record: AudioRecord? = null

            try {
                val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                val bufferSize = maxOf(minBufSize * 2, CHUNK_SIZE_BYTES * 4, 8192)

                record = createAudioRecord(bufferSize)
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord failed to initialize")
                    isStreaming = false
                    return@Thread
                }

                audioRecord = record
                record.startRecording()
                Log.i(TAG, "AudioRecord started at ${SAMPLE_RATE}Hz 16-bit Mono (64ms/2048B chunks)")

                val chunkBuffer = ByteArray(CHUNK_SIZE_BYTES)

                while (isStreaming) {
                    // Auto-stop after 90 seconds without viewer heartbeat
                    if (System.currentTimeMillis() - lastHeartbeatTime > 90000L) {
                        Log.i(TAG, "Live audio auto-stopped: no viewer heartbeat for 90s")
                        isStreaming = false
                        break
                    }

                    // Read 2048 bytes (1024 samples) using blocking read for sample-accurate timing
                    val read = record.read(chunkBuffer, 0, CHUNK_SIZE_BYTES, AudioRecord.READ_BLOCKING)

                    if (read == CHUNK_SIZE_BYTES) {
                        val ws = activeWebSocket
                        if (ws != null && isWsConnected) {
                            val byteString = chunkBuffer.toByteString(0, read)
                            val sent = ws.send(byteString)
                            if (!sent) {
                                triggerReconnect()
                            }
                        } else {
                            // If socket dropped or reconnecting, ensure connection attempt is active
                            triggerReconnect()
                        }
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read returned error code: $read")
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception in live audio recording loop", e)
            } finally {
                try {
                    record?.stop()
                    record?.release()
                } catch (_: Exception) {}
                audioRecord = null
                isStreaming = false
                try {
                    activeWebSocket?.close(1000, "Audio streaming stopped")
                } catch (_: Exception) {}
                activeWebSocket = null
                isWsConnected = false
                LiveAudioStreamingService.stop(appContext)
                Log.i(TAG, "Live audio streaming cleaned up")
            }
        }.apply {
            name = "SilentSnap-WSAudioRecorder"
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        return true
    }

    /**
     * Tries VOICE_RECOGNITION first (disables aggressive noise-gating/voice-ducking),
     * then falls back to MIC and DEFAULT if necessary.
     */
    private fun createAudioRecord(bufferSize: Int): AudioRecord? {
        val audioSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )

        for (source in audioSources) {
            try {
                val record = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord successfully created with source=$source, bufSize=$bufferSize")
                    return record
                } else {
                    record.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord source $source failed: ${e.message}")
            }
        }
        return null
    }

    private fun connectWebSocket() {
        val client = okHttpClient ?: return
        if (currentWsUrl.isEmpty()) return

        Log.i(TAG, "Connecting live audio WebSocket to: $currentWsUrl")
        val request = Request.Builder().url(currentWsUrl).build()

        activeWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "🎙️ Live audio WebSocket connected successfully!")
                isWsConnected = true
                isReconnecting = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Live audio WebSocket error: ${t.message}")
                isWsConnected = false
                if (isStreaming) {
                    triggerReconnect()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Live audio WebSocket closed (code=$code, reason=$reason)")
                isWsConnected = false
                if (isStreaming && code != 1000) {
                    triggerReconnect()
                }
            }
        })
    }

    private fun triggerReconnect() {
        if (!isStreaming || isReconnecting) return
        isReconnecting = true
        Thread {
            try {
                Thread.sleep(1500)
                if (isStreaming) {
                    Log.i(TAG, "Attempting WebSocket auto-reconnect...")
                    try {
                        activeWebSocket?.cancel()
                    } catch (_: Exception) {}
                    connectWebSocket()
                }
            } catch (_: InterruptedException) {
            } finally {
                isReconnecting = false
            }
        }.apply {
            name = "SilentSnap-WSRetry"
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stopLiveAudio(context: Context) {
        if (!isStreaming) return
        Log.i(TAG, "Stopping live audio stream...")
        isStreaming = false
        recordThread?.interrupt()
        recordThread = null

        try {
            activeWebSocket?.close(1000, "Audio streaming stopped by user")
        } catch (_: Exception) {}
        activeWebSocket = null
        isWsConnected = false

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        LiveAudioStreamingService.stop(context.applicationContext)
    }

    fun keepLiveAudioAlive() {
        lastHeartbeatTime = System.currentTimeMillis()
    }
}
