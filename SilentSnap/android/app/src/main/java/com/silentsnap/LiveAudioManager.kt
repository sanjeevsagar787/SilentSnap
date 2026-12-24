package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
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
import kotlin.math.abs

/**
 * Ultra-low-latency real-time live microphone streaming over WebSockets.
 * Streams raw binary PCM (16kHz 16-bit Mono) directly to the Node.js backend.
 * Waits for LiveAudioStreamingService to enter foreground (MICROPHONE type) before starting
 * AudioRecord, monitors for all-zero silent captures, and automatically falls back across
 * audio sources and sample rates (16kHz -> 48kHz -> 44.1kHz downsampled to 16kHz).
 */
object LiveAudioManager {

    private const val TAG = "LiveAudioManager"
    const val SAMPLE_RATE = 16000
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

    // 1024 samples = 2048 bytes = 64ms per audio packet at 16kHz
    private const val CHUNK_SAMPLES = 1024
    private const val CHUNK_SIZE_BYTES = CHUNK_SAMPLES * 2
    private const val SILENT_CHUNKS_BEFORE_FALLBACK = 20 // ~1.28s of exact zeros

    private data class CaptureProfile(
        val source: Int,
        val sourceName: String,
        val sampleRate: Int
    )

    private val CAPTURE_PROFILES = listOf(
        CaptureProfile(MediaRecorder.AudioSource.MIC, "MIC", 16000),
        CaptureProfile(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION", 16000),
        CaptureProfile(MediaRecorder.AudioSource.CAMCORDER, "CAMCORDER", 16000),
        CaptureProfile(MediaRecorder.AudioSource.DEFAULT, "DEFAULT", 16000),
        CaptureProfile(MediaRecorder.AudioSource.MIC, "MIC_48K", 48000),
        CaptureProfile(MediaRecorder.AudioSource.MIC, "MIC_44K", 44100)
    )

    @Volatile var isStreaming: Boolean = false
        private set

    @Volatile var activeSourceName: String = ""
        private set

    @Volatile var lastError: String = ""
        private set

    @Volatile var lastPeak: Int = 0
        private set

    @Volatile var isClientSilenced: Boolean = false
        private set

    @Volatile var isMicMuted: Boolean = false
        private set

    @Volatile private var lastHeartbeatTime: Long = 0L
    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null

    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isReconnecting: Boolean = false
    private var okHttpClient: OkHttpClient? = null
    private var currentWsUrl: String = ""

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @Synchronized
    fun startLiveAudio(context: Context, serverUrl: String): Boolean {
        lastHeartbeatTime = System.currentTimeMillis()

        if (isStreaming && recordThread?.isAlive == true) {
            Log.i(TAG, "Live audio streaming already active, refreshed heartbeat")
            return true
        }

        val appContext = context.applicationContext
        if (!hasMicPermission(appContext)) {
            lastError = "RECORD_AUDIO permission not granted"
            Log.w(TAG, "Cannot start live audio: $lastError")
            return false
        }

        if (MeetingVoiceManager.isRecording) {
            lastError = "MeetingVoiceManager is currently recording audio"
            Log.w(TAG, "Cannot start live audio: $lastError")
            return false
        }

        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        isMicMuted = try { audioManager?.isMicrophoneMute == true } catch (_: Exception) { false }
        lastError = ""
        lastPeak = 0
        isClientSilenced = false
        activeSourceName = ""
        isStreaming = true

        // 1. Initialize OkHttpClient & WebSocket URL
        val client = OkHttpClient.Builder()
            .pingInterval(10, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // continuous live stream
            .retryOnConnectionFailure(true)
            .build()
        okHttpClient = client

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

        // 2. Start Audio Capture Thread: wait for MICROPHONE FGS BEFORE calling AudioRecord.startRecording()
        recordThread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            Log.i(TAG, "Live audio thread started — waiting for MICROPHONE foreground service...")
            var record: AudioRecord? = null

            try {
                val fgsOk = LiveAudioStreamingService.startAndWait(appContext, 3500L)
                if (!isStreaming) {
                    return@Thread
                }
                if (!fgsOk) {
                    val fgsErr = LiveAudioStreamingService.lastStartError
                    lastError = if (fgsErr.isNotBlank()) {
                        "Mic FGS failed: $fgsErr"
                    } else {
                        "Mic foreground service did not enter foreground in time"
                    }
                    Log.w(TAG, "$lastError (attempting AudioRecord anyway in case app is foreground)")
                }

                // Connect WebSocket once FGS startup attempt completes
                connectWebSocket()

                var profileIdx = 0
                var exhaustedFallbacks = false
                var consecutiveSilentChunks = 0
                var chunksOnProfile = 0
                var activeProfile: CaptureProfile? = null
                var inShortBuf = ShortArray(CHUNK_SAMPLES)
                val chunkBuffer = ByteArray(CHUNK_SIZE_BYTES)

                fun openNextValidProfile(): AudioRecord? {
                    while (profileIdx < CAPTURE_PROFILES.size && isStreaming) {
                        val candidate = CAPTURE_PROFILES[profileIdx]
                        profileIdx++
                        val created = createAudioRecord(candidate)
                        if (created != null) {
                            activeProfile = candidate
                            activeSourceName = "${candidate.sourceName}@${candidate.sampleRate}"
                            val inSamples = if (candidate.sampleRate == SAMPLE_RATE) {
                                CHUNK_SAMPLES
                            } else {
                                Math.round(CHUNK_SAMPLES.toDouble() * candidate.sampleRate / SAMPLE_RATE).toInt()
                            }
                            inShortBuf = ShortArray(inSamples)
                            consecutiveSilentChunks = 0
                            chunksOnProfile = 0
                            Log.i(TAG, "Switched live audio capture to $activeSourceName (inSamples=$inSamples)")
                            return created
                        }
                    }
                    return null
                }

                record = openNextValidProfile()
                if (record == null) {
                    lastError = "AudioRecord failed to initialize on all sources/sample rates"
                    Log.e(TAG, lastError)
                    isStreaming = false
                    return@Thread
                }
                audioRecord = record

                while (isStreaming) {
                    // Auto-stop after 90 seconds without viewer heartbeat
                    if (System.currentTimeMillis() - lastHeartbeatTime > 90000L) {
                        Log.i(TAG, "Live audio auto-stopped: no viewer heartbeat for 90s")
                        isStreaming = false
                        break
                    }

                    val active = record ?: break
                    val profile = activeProfile ?: break
                    val peak = readChunkAs16kLePcm(active, profile.sampleRate, inShortBuf, chunkBuffer)
                    if (peak < 0) {
                        Log.w(TAG, "AudioRecord read returned error code=$peak on $activeSourceName")
                        lastError = "AudioRecord read error $peak on $activeSourceName"
                        try { Thread.sleep(15) } catch (_: InterruptedException) { break }
                        continue
                    }

                    lastPeak = peak
                    chunksOnProfile++

                    // Check Android 10+ OS microphone silencing flag periodically
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && chunksOnProfile % 8 == 1) {
                        try {
                            isClientSilenced = active.activeRecordingConfiguration?.isClientSilenced == true
                            isMicMuted = audioManager?.isMicrophoneMute == true
                        } catch (_: Exception) {}
                    }

                    val ws = activeWebSocket
                    if (ws != null && isWsConnected) {
                        ws.send(chunkBuffer.toByteString(0, CHUNK_SIZE_BYTES))
                    }

                    if (peak == 0) {
                        consecutiveSilentChunks++
                        if (!exhaustedFallbacks && consecutiveSilentChunks >= SILENT_CHUNKS_BEFORE_FALLBACK) {
                            Log.w(TAG, "$activeSourceName returned $consecutiveSilentChunks consecutive silent chunks (clientSilenced=$isClientSilenced, micMuted=$isMicMuted)")
                            val old = record
                            record = null
                            audioRecord = null
                            try {
                                old?.stop()
                                old?.release()
                            } catch (_: Exception) {}

                            val nextRec = openNextValidProfile()
                            if (nextRec != null) {
                                record = nextRec
                                audioRecord = nextRec
                            } else {
                                // All profiles returned pure zeros — stay on MIC@16kHz so audio resumes automatically if OS un-silences
                                exhaustedFallbacks = true
                                val fallback = CAPTURE_PROFILES[0]
                                val stay = createAudioRecord(fallback)
                                if (stay != null) {
                                    activeProfile = fallback
                                    activeSourceName = "${fallback.sourceName}@${fallback.sampleRate}"
                                    inShortBuf = ShortArray(CHUNK_SAMPLES)
                                    record = stay
                                    audioRecord = stay
                                }
                                lastError = buildSilenceDiagnosis(fgsOk)
                                Log.e(TAG, lastError)
                            }
                        } else if (exhaustedFallbacks && consecutiveSilentChunks >= SILENT_CHUNKS_BEFORE_FALLBACK) {
                            lastError = buildSilenceDiagnosis(fgsOk)
                        }
                    } else {
                        consecutiveSilentChunks = 0
                        if (lastError.isNotBlank() && lastError.startsWith("Silent PCM")) {
                            lastError = ""
                        }
                    }
                }
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}: ${e.message ?: "recording loop exception"}"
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

    private fun buildSilenceDiagnosis(fgsOk: Boolean): String {
        return when {
            isMicMuted -> "Silent PCM: Android microphone is muted"
            isClientSilenced -> "Silent PCM: Android OS silenced mic capture (background/privacy/call)"
            !fgsOk -> "Silent PCM: Mic FGS blocked (${LiveAudioStreamingService.lastStartError})"
            else -> "Silent PCM: All mic sources returned 0x00 (fgs=true, fg=${LiveCameraManager.isAppInForeground})"
        }
    }

    private fun createAudioRecord(profile: CaptureProfile): AudioRecord? {
        return try {
            val minBufSize = AudioRecord.getMinBufferSize(profile.sampleRate, CHANNEL_CONFIG, AUDIO_FORMAT)
            if (minBufSize <= 0) {
                Log.w(TAG, "Invalid minBufSize=$minBufSize for ${profile.sourceName}@${profile.sampleRate}")
                return null
            }
            val targetChunkBytes = if (profile.sampleRate == SAMPLE_RATE) {
                CHUNK_SIZE_BYTES
            } else {
                Math.round(CHUNK_SAMPLES.toDouble() * profile.sampleRate / SAMPLE_RATE).toInt() * 2
            }
            val bufferSize = maxOf(minBufSize * 2, targetChunkBytes * 4, 8192)
            val record = AudioRecord(
                profile.source,
                profile.sampleRate,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord not initialized for ${profile.sourceName}@${profile.sampleRate}")
                record.release()
                return null
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Log.w(TAG, "AudioRecord failed to enter RECORDING state for ${profile.sourceName}@${profile.sampleRate}")
                try { record.release() } catch (_: Exception) {}
                return null
            }
            Log.i(TAG, "AudioRecord started: ${profile.sourceName}@${profile.sampleRate} (bufSize=$bufferSize)")
            record
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord ${profile.sourceName}@${profile.sampleRate} failed: ${e.message}")
            null
        }
    }

    /**
     * Reads one exact 64ms chunk, resampling to 1024 samples of 16kHz little-endian 16-bit PCM.
     * Returns peak |sample| (0..32767), or negative AudioRecord error code.
     */
    private fun readChunkAs16kLePcm(
        record: AudioRecord,
        srcRate: Int,
        inShortBuf: ShortArray,
        outBytes: ByteArray
    ): Int {
        var filled = 0
        while (filled < inShortBuf.size && isStreaming) {
            val read = record.read(inShortBuf, filled, inShortBuf.size - filled, AudioRecord.READ_BLOCKING)
            if (read < 0) return read
            if (read == 0) {
                try { Thread.sleep(5) } catch (_: InterruptedException) { return -1 }
            } else {
                filled += read
            }
        }
        if (filled < inShortBuf.size) return -1

        var peak = 0
        if (srcRate == SAMPLE_RATE) {
            for (i in 0 until CHUNK_SAMPLES) {
                val s = inShortBuf[i].toInt()
                val a = abs(s)
                if (a > peak) peak = a
                outBytes[i * 2] = (s and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
        } else {
            val ratio = inShortBuf.size.toDouble() / CHUNK_SAMPLES.toDouble()
            for (i in 0 until CHUNK_SAMPLES) {
                val start = (i * ratio).toInt().coerceIn(0, inShortBuf.size - 1)
                val end = (((i + 1) * ratio).toInt()).coerceIn(start + 1, inShortBuf.size)
                var sum = 0
                for (j in start until end) {
                    sum += inShortBuf[j].toInt()
                }
                val s = (sum / (end - start)).coerceIn(-32768, 32767)
                val a = abs(s)
                if (a > peak) peak = a
                outBytes[i * 2] = (s and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
        }
        return peak
    }

    private fun connectWebSocket() {
        val client = okHttpClient ?: return
        if (currentWsUrl.isEmpty() || !isStreaming) return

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
                    scheduleReconnect()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Live audio WebSocket closed (code=$code, reason=$reason)")
                isWsConnected = false
                if (isStreaming && code != 1000) {
                    scheduleReconnect()
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (!isStreaming || isReconnecting || isWsConnected) return
        isReconnecting = true
        Thread {
            try {
                Thread.sleep(2500)
                if (isStreaming && !isWsConnected) {
                    Log.i(TAG, "Reconnecting live audio WebSocket...")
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
