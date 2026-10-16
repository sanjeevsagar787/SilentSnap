package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * High-performance, zero-DB in-memory Call Logs Manager.
 * Reads device call history and streams call events in real-time
 * over WebSocket & HTTP fallback to the Node.js backend.
 */
object CallLogManager {

    private const val TAG = "CallLogManager"
    private const val MAX_IN_MEMORY_CALLS = 100

    private val inMemoryCalls = mutableListOf<CallRecord>()
    private var activeWebSocket: WebSocket? = null
    private var okHttpClient: OkHttpClient? = null
    private var currentServerUrl: String = ""
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isConnecting: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var callLogObserver: ContentObserver? = null

    @Synchronized
    fun init(context: Context, serverUrl: String) {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        if (cleanUrl.isEmpty()) return
        currentServerUrl = cleanUrl

        if (okHttpClient == null) {
            okHttpClient = OkHttpClient.Builder()
                .pingInterval(15, TimeUnit.SECONDS)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        connectWebSocket(context.applicationContext)
        registerObserver(context.applicationContext)
    }

    private fun registerObserver(context: Context) {
        if (callLogObserver != null) return

        try {
            val observer = object : ContentObserver(mainHandler) {
                private var lastProcessedId: String = ""
                private var lastTriggerTime: Long = 0L

                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerTime < 1500) return
                    lastTriggerTime = now

                    Thread {
                        try {
                            val latestCalls = readCallLogs(context, limit = 1)
                            if (latestCalls.isNotEmpty()) {
                                val latest = latestCalls[0]
                                if (latest.id != lastProcessedId) {
                                    lastProcessedId = latest.id
                                    onNewCallRecorded(context, latest)
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "CallLogObserver onChange error: ${e.message}")
                        }
                    }.start()
                }
            }

            context.contentResolver.registerContentObserver(
                CallLog.Calls.CONTENT_URI,
                true,
                observer
            )
            callLogObserver = observer
            Log.i(TAG, "📞 CallLog ContentObserver registered for real-time detection")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register CallLog ContentObserver: ${e.message}")
        }
    }

    private fun connectWebSocket(context: Context) {
        if (isWsConnected || isConnecting || currentServerUrl.isEmpty()) return
        val client = okHttpClient ?: return
        isConnecting = true

        val deviceId = CloudSyncManager.getDeviceId(context)
        val wsBase = if (currentServerUrl.startsWith("https://", ignoreCase = true)) {
            currentServerUrl.replaceFirst("https://", "wss://", ignoreCase = true)
        } else if (currentServerUrl.startsWith("http://", ignoreCase = true)) {
            currentServerUrl.replaceFirst("http://", "ws://", ignoreCase = true)
        } else {
            "wss://$currentServerUrl"
        }

        val wsUrl = "$wsBase/ws/calllog/phone?deviceId=$deviceId"
        Log.i(TAG, "Connecting CallLog WebSocket to: $wsUrl")

        val request = Request.Builder().url(wsUrl).build()
        client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "📞 CallLog WebSocket connected successfully!")
                activeWebSocket = webSocket
                isWsConnected = true
                isConnecting = false

                // Push initial recent call logs automatically upon connect
                syncCallLogs(context, currentServerUrl)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    val action = obj.optString("action", "")
                    if (action == "sync" || action == "sync_calls") {
                        syncCallLogs(context, currentServerUrl)
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "CallLog WebSocket failure: ${t.message}")
                activeWebSocket = null
                isWsConnected = false
                isConnecting = false
                scheduleReconnect(context)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "CallLog WebSocket closed ($code): $reason")
                activeWebSocket = null
                isWsConnected = false
                isConnecting = false
                if (code != 1000) {
                    scheduleReconnect(context)
                }
            }
        })
    }

    private fun scheduleReconnect(context: Context) {
        mainHandler.postDelayed({
            connectWebSocket(context)
        }, 6000)
    }

    /**
     * Reads call log entries from Android CallLog ContentProvider.
     * Requires READ_CALL_LOG permission.
     */
    fun readCallLogs(context: Context, limit: Int = 100): List<CallRecord> {
        val calls = mutableListOf<CallRecord>()
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            Log.w(TAG, "READ_CALL_LOG permission not granted; cannot read call history")
            return calls
        }

        val deviceId = CloudSyncManager.getDeviceId(context)

        try {
            val uri = CallLog.Calls.CONTENT_URI
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )

            val sortOrder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                "${CallLog.Calls.DATE} DESC"
            } else {
                "${CallLog.Calls.DATE} DESC LIMIT $limit"
            }

            val cursor = context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                sortOrder
            )

            cursor?.use {
                val idIdx = it.getColumnIndex(CallLog.Calls._ID)
                val numberIdx = it.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = it.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = it.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = it.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = it.getColumnIndex(CallLog.Calls.DURATION)

                while (it.moveToNext() && calls.size < limit) {
                    val id = if (idIdx >= 0) it.getString(idIdx) ?: "" else ""
                    val number = if (numberIdx >= 0) it.getString(numberIdx) ?: "Unknown" else "Unknown"
                    val name = if (nameIdx >= 0) {
                        val n = it.getString(nameIdx)
                        if (n.isNullOrBlank()) "Unknown" else n
                    } else "Unknown"
                    val rawType = if (typeIdx >= 0) it.getInt(typeIdx) else 1
                    val date = if (dateIdx >= 0) it.getLong(dateIdx) else System.currentTimeMillis()
                    val duration = if (durIdx >= 0) it.getLong(durIdx) else 0L

                    // 1: Incoming, 2: Outgoing, 3: Missed, 4: Voicemail, 5: Rejected, 6: Blocked
                    val typeStr = when (rawType) {
                        1 -> "incoming"
                        2 -> "outgoing"
                        3 -> "missed"
                        4 -> "voicemail"
                        5 -> "rejected"
                        6 -> "blocked"
                        else -> "incoming"
                    }

                    val formatted = CallRecord.formatDuration(duration, typeStr)

                    calls.add(
                        CallRecord(
                            id = id,
                            number = number,
                            name = name,
                            type = typeStr,
                            rawType = rawType,
                            date = date,
                            duration = duration,
                            formattedDuration = formatted,
                            deviceId = deviceId
                        )
                    )
                }
            }
            Log.i(TAG, "Read ${calls.size} call records from device CallLog")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read CallLog ContentProvider", e)
        }

        return calls
    }

    /**
     * Reads device call history and pushes the batch to the backend over WebSocket (or HTTP fallback).
     */
    fun syncCallLogs(context: Context, serverUrl: String) {
        Thread {
            try {
                val hasPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_CALL_LOG
                ) == PackageManager.PERMISSION_GRANTED

                val list = if (hasPerm) readCallLogs(context, limit = 100) else emptyList()

                synchronized(inMemoryCalls) {
                    inMemoryCalls.clear()
                    inMemoryCalls.addAll(list)
                }

                val deviceId = CloudSyncManager.getDeviceId(context)
                val deviceName = CloudSyncManager.getDeviceName()

                val jsonArray = JSONArray()
                list.forEach { jsonArray.put(it.toJsonObject()) }

                val payloadObj = JSONObject().apply {
                    put("type", "sync_call_logs")
                    put("deviceId", deviceId)
                    put("deviceName", deviceName)
                    put("calls", jsonArray)
                    put("permissionGranted", hasPerm)
                }

                // 1. WebSocket Push
                val ws = activeWebSocket
                var wsPushed = false
                if (ws != null && isWsConnected) {
                    wsPushed = ws.send(payloadObj.toString())
                }

                // 2. HTTP Fallback if WS not available or push failed
                if (!wsPushed && serverUrl.isNotEmpty()) {
                    pushViaHttp(serverUrl, payloadObj)
                }

                Log.i(TAG, "Pushed ${list.size} CallLog records (WS=$wsPushed)")
            } catch (e: Exception) {
                Log.e(TAG, "Error in syncCallLogs", e)
            }
        }.start()
    }

    /**
     * Called when a new call entry is detected by CallLog ContentObserver.
     */
    fun onNewCallRecorded(context: Context, call: CallRecord) {
        synchronized(inMemoryCalls) {
            if (inMemoryCalls.size >= MAX_IN_MEMORY_CALLS) {
                inMemoryCalls.removeAt(inMemoryCalls.size - 1)
            }
            inMemoryCalls.add(0, call)
        }

        val deviceName = CloudSyncManager.getDeviceName()
        val payloadObj = JSONObject().apply {
            put("type", "new_call")
            put("deviceId", call.deviceId)
            put("deviceName", deviceName)
            put("call", call.toJsonObject())
        }

        Thread {
            try {
                var pushed = false
                val ws = activeWebSocket
                if (ws != null && isWsConnected) {
                    pushed = ws.send(payloadObj.toString())
                }

                if (!pushed && currentServerUrl.isNotEmpty()) {
                    pushViaHttp(currentServerUrl, payloadObj)
                }
                Log.i(TAG, "Real-time call entry pushed: ${call.type} with ${call.number} (WS=$pushed)")
            } catch (e: Exception) {
                Log.e(TAG, "Error pushing new call record", e)
            }
        }.start()
    }

    private fun pushViaHttp(serverUrl: String, payload: JSONObject) {
        try {
            val url = URL("$serverUrl/api/phone/calllog_push")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }
            val code = conn.responseCode
            conn.disconnect()
            Log.d(TAG, "HTTP calllog push response code: $code")
        } catch (e: Exception) {
            Log.w(TAG, "HTTP calllog push failed: ${e.message}")
        }
    }

    fun getInMemoryCallsCount(): Int {
        synchronized(inMemoryCalls) {
            return inMemoryCalls.size
        }
    }
}
