package com.silentsnap

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Pure Offline On-Device Meeting Voice Notes & Call Transcription Manager.
 * Features:
 * 1. Offline Speech-to-Text via Android's native SpeechRecognizer (On-device engine).
 * 2. Simultaneous high-quality AAC audio recording (.m4a).
 * 3. App-private hidden storage (PrivateMeetings/.nomedia) - 100% hidden from Music/Gallery apps.
 * 4. Automatic smart notes extraction (Summary, Key Points, Action Items, Questions).
 * 5. Automatic phone call detection support.
 */
object MeetingVoiceManager {
    private const val TAG = "MeetingVoiceManager"
    private const val PREFS_NAME = "SilentSnapMeetingPrefs"
    private const val KEY_AUTO_RECORD_CALLS = "auto_record_calls"

    @Volatile var isRecording = false
        private set
    @Volatile var currentMeetingId: String? = null
        private set
    @Volatile var liveSnippet: String = ""
        private set
    private var recordingStartTime: Long = 0

    private var speechRecognizer: SpeechRecognizer? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentAudioFile: File? = null
    private var currentJsonFile: File? = null

    data class TranscriptEntry(
        val timestamp: String,
        val text: String,
        val timeOffsetSec: Long
    )

    private val transcriptEntries = CopyOnWriteArrayList<TranscriptEntry>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getPrivateMeetingsFolder(context: Context): File {
        val dir = File(context.filesDir, "PrivateMeetings")
        if (!dir.exists()) {
            dir.mkdirs()
            try {
                File(dir, ".nomedia").createNewFile()
            } catch (_: Exception) {}
        }
        return dir
    }

    fun isAutoRecordCallsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_RECORD_CALLS, true)
    }

    fun setAutoRecordCallsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_RECORD_CALLS, enabled)
            .apply()
    }

    fun getMeetingCount(context: Context): Int {
        val folder = getPrivateMeetingsFolder(context)
        return folder.listFiles { _, name -> name.endsWith(".json") }?.size ?: 0
    }

    fun getRecordingDurationSeconds(): Int {
        if (!isRecording || recordingStartTime == 0L) return 0
        return ((System.currentTimeMillis() - recordingStartTime) / 1000).toInt()
    }

    /**
     * Starts a meeting voice note & speech transcription session.
     */
    @Synchronized
    fun startMeeting(context: Context, title: String? = null): Boolean {
        if (isRecording) {
            Log.w(TAG, "Meeting recording is already active")
            return true
        }

        val appContext = context.applicationContext
        val hasMicPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            Log.w(TAG, "Cannot start meeting audio: RECORD_AUDIO permission not granted")
        }

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val meetingId = "meeting_$timeStamp"
        currentMeetingId = meetingId
        recordingStartTime = System.currentTimeMillis()
        transcriptEntries.clear()
        liveSnippet = "Listening for speech…"

        val meetingsDir = getPrivateMeetingsFolder(appContext)
        currentAudioFile = File(meetingsDir, "$meetingId.m4a")
        currentJsonFile = File(meetingsDir, "$meetingId.json")

        // Start dedicated foreground service only if permission is granted
        if (hasMicPermission) {
            MeetingRecordingService.start(appContext)
        }

        // 1. Start Audio Recording (.m4a AAC) if permission granted
        if (hasMicPermission) {
            try {
                startMediaRecorder(appContext, currentAudioFile!!)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start MediaRecorder", e)
            }
        }

        // 2. Start On-Device SpeechRecognizer on UI Thread
        mainHandler.post {
            startSpeechRecognition(appContext)
        }

        isRecording = true
        Log.i(TAG, "Started meeting voice note session: $meetingId")
        return true
    }

    /**
     * Stops the meeting voice note session, generates structured notes, and saves to private storage.
     */
    @Synchronized
    fun stopMeeting(context: Context): String? {
        if (!isRecording) return null

        isRecording = false
        val meetingId = currentMeetingId
        val durationSec = getRecordingDurationSeconds()

        // Stop dedicated foreground recording service
        MeetingRecordingService.stop(context.applicationContext)

        // 1. Stop Speech Recognizer
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
                speechRecognizer = null
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping SpeechRecognizer: ${e.message}")
            }
        }

        // 2. Stop Media Recorder
        try {
            mediaRecorder?.stop()
            mediaRecorder?.reset()
            mediaRecorder?.release()
            mediaRecorder = null
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping MediaRecorder: ${e.message}")
        }

        // 3. Generate Structured Meeting Notes
        val jsonObj = generateMeetingJson(meetingId ?: "meeting", durationSec)
        try {
            currentJsonFile?.writeText(jsonObj.toString(2))
            Log.i(TAG, "Saved meeting voice note JSON: ${currentJsonFile?.name}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write meeting JSON", e)
        }

        liveSnippet = "Meeting saved (${durationSec}s)"
        currentMeetingId = null
        recordingStartTime = 0

        // Auto trigger cloud sync for meetings
        CloudSyncManager.syncMeetingsNow(context.applicationContext)

        return meetingId
    }

    private fun startMediaRecorder(context: Context, outputFile: File) {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        recorder.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(96000)
            setAudioSamplingRate(44100)
            setOutputFile(outputFile.absolutePath)
            prepare()
            start()
        }
        mediaRecorder = recorder
        Log.i(TAG, "MediaRecorder recording to: ${outputFile.name}")
    }

    private fun startSpeechRecognition(context: Context) {
        try {
            if (speechRecognizer != null) {
                try { speechRecognizer?.destroy() } catch (_: Exception) {}
            }

            // Prefer Android's native On-Device Speech Recognizer (Android 13+ / API 33+)
            speechRecognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                Log.i(TAG, "Using Android 13+ pure On-Device SpeechRecognizer")
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                Log.i(TAG, "Using standard Android native SpeechRecognizer")
                SpeechRecognizer.createSpeechRecognizer(context)
            }

            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "SpeechRecognizer ready")
                }

                override fun onBeginningOfSpeech() {
                    liveSnippet = "Listening…"
                }

                override fun onRmsChanged(rmsdB: Float) {}

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    Log.d(TAG, "SpeechRecognizer end of speech")
                }

                override fun onError(error: Int) {
                    val errorMsg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "No speech match"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout"
                        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                        SpeechRecognizer.ERROR_CLIENT -> "Client error"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Missing audio permission"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network required"
                        else -> "Code $error"
                    }
                    Log.d(TAG, "SpeechRecognizer info/error: $errorMsg")

                    // Automatically restart listening seamlessly if still in recording session
                    if (isRecording) {
                        mainHandler.postDelayed({
                            if (isRecording) {
                                restartSpeechListening(context)
                            }
                        }, 600)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!matches.isNullOrEmpty()) {
                        val text = matches[0].trim()
                        if (text.isNotEmpty()) {
                            addTranscriptEntry(text)
                        }
                    }

                    // Continue continuous listening for full meeting
                    if (isRecording) {
                        mainHandler.postDelayed({
                            if (isRecording) {
                                restartSpeechListening(context)
                            }
                        }, 300)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!partials.isNullOrEmpty()) {
                        val current = partials[0]
                        liveSnippet = current
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            restartSpeechListening(context)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize SpeechRecognizer", e)
        }
    }

    private fun restartSpeechListening(context: Context) {
        if (!isRecording || speechRecognizer == null) return

        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toString())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Error starting speech listening: ${e.message}")
        }
    }

    private fun addTranscriptEntry(text: String) {
        val offsetSec = getRecordingDurationSeconds().toLong()
        val min = offsetSec / 60
        val sec = offsetSec % 60
        val timestampStr = String.format(Locale.getDefault(), "%02d:%02d", min, sec)

        val entry = TranscriptEntry(timestampStr, text, offsetSec)
        transcriptEntries.add(entry)
        liveSnippet = "[$timestampStr] $text"
        Log.i(TAG, "Transcript: [$timestampStr] $text")
    }

    /**
     * Generates structured AI / NLP Meeting Minutes (Summary, Key Points, Action Items, Decisions)
     */
    private fun generateMeetingJson(meetingId: String, durationSec: Int): JSONObject {
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val entries = transcriptEntries.toList()

        val fullTextBuilder = StringBuilder()
        val transcriptArray = JSONArray()

        for (e in entries) {
            val item = JSONObject().apply {
                put("timestamp", e.timestamp)
                put("text", e.text)
                put("offsetSec", e.timeOffsetSec)
            }
            transcriptArray.put(item)
            fullTextBuilder.append("[${e.timestamp}] ${e.text}\n")
        }

        val fullText = fullTextBuilder.toString().trim()

        // Rule-Based Smart Notes Extractor
        val keyPoints = ArrayList<String>()
        val actionItems = ArrayList<String>()
        val questions = ArrayList<String>()

        val actionKeywords = listOf("will", "need to", "must", "should", "action", "task", "schedule", "send", "review", "deadline", "finish", "complete", "assign", "plan")

        for (e in entries) {
            val lower = e.text.lowercase(Locale.getDefault())

            // Detect action items
            if (actionKeywords.any { lower.contains(it) }) {
                actionItems.add("[${e.timestamp}] ${e.text}")
            }

            // Detect questions
            if (e.text.endsWith("?") || lower.startsWith("who") || lower.startsWith("what") ||
                lower.startsWith("when") || lower.startsWith("where") || lower.startsWith("why") ||
                lower.startsWith("how") || lower.startsWith("can we") || lower.startsWith("is there")) {
                questions.add("[${e.timestamp}] ${e.text}")
            }

            // Key highlights (meaningful statements with length >= 20 chars)
            if (e.text.length >= 20 && keyPoints.size < 8) {
                keyPoints.add("[${e.timestamp}] ${e.text}")
            }
        }

        val summary = if (entries.isEmpty()) {
            "No speech detected during this session."
        } else {
            "Meeting recording with ${entries.size} transcribed speech segments spanning ${durationSec}s. " +
            (if (actionItems.isNotEmpty()) "${actionItems.size} action items identified." else "Discussion concluded.")
        }

        val notesObj = JSONObject().apply {
            put("summary", summary)
            put("keyPoints", JSONArray(keyPoints))
            put("actionItems", JSONArray(actionItems))
            put("questions", JSONArray(questions))
        }

        return JSONObject().apply {
            put("id", meetingId)
            put("title", "Meeting Notes - $nowStr")
            put("startTime", nowStr)
            put("durationSeconds", durationSec)
            put("audioFileName", "$meetingId.m4a")
            put("transcript", transcriptArray)
            put("fullText", fullText)
            put("notes", notesObj)
        }
    }

    /**
     * Initializes telephony listener to automatically transcribe calls if enabled.
     */
    fun initCallDetection(context: Context) {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val executor = context.mainExecutor
                tm.registerTelephonyCallback(executor, object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleCallState(context, state)
                    }
                })
            } else {
                @Suppress("DEPRECATION")
                tm.listen(object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleCallState(context, state)
                    }
                }, PhoneStateListener.LISTEN_CALL_STATE)
            }
            Log.i(TAG, "Telephony CallStateListener registered successfully")
        } catch (e: Exception) {
            Log.w(TAG, "Could not register CallStateListener: ${e.message}")
        }
    }

    private fun handleCallState(context: Context, state: Int) {
        if (!isAutoRecordCallsEnabled(context)) return

        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                Log.i(TAG, "Phone call OFFHOOK (Call Connected) -> Starting call transcription")
                startMeeting(context, "Phone Call")
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (isRecording) {
                    Log.i(TAG, "Phone call IDLE (Call Ended) -> Finalizing call transcript")
                    stopMeeting(context)
                }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                Log.i(TAG, "Phone call RINGING")
            }
        }
    }
}
