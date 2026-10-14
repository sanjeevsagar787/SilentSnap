package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Manages real-time live microphone streaming from Android to the Node.js server.
 * Uses AudioRecord to capture raw 16kHz 16-bit PCM Mono audio chunks
 * with ultra-low latency and zero disk storage wear.
 */
object LiveAudioManager {

    private const val TAG = "LiveAudioManager"
    const val SAMPLE_RATE = 16000
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private const val CHUNK_SIZE_BYTES = 4096 // 2048 samples = 128ms of audio per chunk

    @Volatile var isStreaming: Boolean = false
        private set

    @Volatile private var lastHeartbeatTime: Long = 0L
    private var audioRecord: AudioRecord? = null
    private var streamThread: Thread? = null

    @Synchronized
    fun startLiveAudio(context: Context, serverUrl: String): Boolean {
        lastHeartbeatTime = System.currentTimeMillis()

        if (isStreaming && streamThread != null && streamThread!!.isAlive) {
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

        // Check if meeting voice recording is currently holding the microphone
        if (MeetingVoiceManager.isRecording) {
            Log.w(TAG, "Cannot start live audio: MeetingVoiceManager is currently recording audio")
            return false
        }

        isStreaming = true

        // Ensure dedicated foreground service with microphone type is running
        LiveAudioStreamingService.start(appContext)

        streamThread = Thread {
            Log.i(TAG, "Live audio stream thread started for: $serverUrl")
            var record: AudioRecord? = null

            try {
                val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                val bufferSize = maxOf(minBufSize, CHUNK_SIZE_BYTES * 2)

                record = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                )

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord failed to initialize (state=${record.state})")
                    isStreaming = false
                    return@Thread
                }

                audioRecord = record
                record.startRecording()
                Log.i(TAG, "AudioRecord started recording at ${SAMPLE_RATE}Hz 16-bit Mono")

                val chunk = ByteArray(CHUNK_SIZE_BYTES)

                while (isStreaming) {
                    // Auto-stop after 90 seconds without viewer heartbeat to save battery and mobile data
                    if (System.currentTimeMillis() - lastHeartbeatTime > 90000L) {
                        Log.i(TAG, "Live audio auto-stopped: no viewer heartbeat for 90s")
                        isStreaming = false
                        break
                    }

                    var totalRead = 0
                    while (isStreaming && totalRead < CHUNK_SIZE_BYTES) {
                        val read = record.read(chunk, totalRead, CHUNK_SIZE_BYTES - totalRead)
                        if (read > 0) {
                            totalRead += read
                        } else {
                            if (read < 0) {
                                Log.w(TAG, "AudioRecord read error code: $read")
                            }
                            break
                        }
                    }

                    if (totalRead > 0) {
                        try {
                            uploadAudioChunk(appContext, serverUrl, chunk, totalRead)
                        } catch (e: Exception) {
                            Log.w(TAG, "Error uploading live audio chunk: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception in live audio loop", e)
            } finally {
                try {
                    record?.stop()
                    record?.release()
                } catch (_: Exception) {}
                audioRecord = null
                isStreaming = false
                LiveAudioStreamingService.stop(appContext)
                Log.i(TAG, "Live audio stream thread finished and cleaned up")
            }
        }.apply {
            name = "SilentSnap-LiveAudio"
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        return true
    }

    @Synchronized
    fun stopLiveAudio(context: Context) {
        if (!isStreaming) return
        Log.i(TAG, "Stopping live audio stream...")
        isStreaming = false
        streamThread?.interrupt()
        streamThread = null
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

    private fun uploadAudioChunk(context: Context, serverUrl: String, pcmBytes: ByteArray, length: Int) {
        val audioBytes = if (length == pcmBytes.size) pcmBytes else pcmBytes.copyOf(length)
        val base64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

        val json = JSONObject().apply {
            put("deviceId", CloudSyncManager.getDeviceId(context))
            put("deviceName", CloudSyncManager.getDeviceName())
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("audioBase64", base64)
            put("sampleRate", SAMPLE_RATE)
            put("format", "pcm16")
            put("timestamp", System.currentTimeMillis())
        }

        val url = URL("$serverUrl/api/phone/live_audio_chunk")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 3000
            readTimeout = 3000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }

        conn.outputStream.use { os ->
            os.write(json.toString().toByteArray(Charsets.UTF_8))
            os.flush()
        }

        val code = conn.responseCode
        if (code != 200) {
            Log.w(TAG, "Live audio chunk upload failed with HTTP status $code")
        }
        conn.disconnect()
    }
}
