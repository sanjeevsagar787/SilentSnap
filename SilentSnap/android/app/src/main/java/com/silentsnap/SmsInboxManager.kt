package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * High-performance, zero-DB in-memory SMS & Inbox Manager.
 * Reads device SMS messages and streams them in real-time over WebSocket
 * to the Node.js backend and browser dashboard.
 */
object SmsInboxManager {

    private const val TAG = "SmsInboxManager"
    private const val MAX_IN_MEMORY_MESSAGES = 100

    private val inMemoryMessages = mutableListOf<Message>()
    private var activeWebSocket: WebSocket? = null
    private var okHttpClient: OkHttpClient? = null
    private var currentServerUrl: String = ""
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isConnecting: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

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

        val wsUrl = "$wsBase/ws/inbox/phone?deviceId=$deviceId"
        Log.i(TAG, "Connecting Inbox WebSocket to: $wsUrl")

        val request = Request.Builder().url(wsUrl).build()
        client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "💬 Inbox WebSocket connected successfully!")
                activeWebSocket = webSocket
                isWsConnected = true
                isConnecting = false

                // Push initial recent inbox messages automatically upon connect
                syncInbox(context, currentServerUrl)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    val action = obj.optString("action", "")
                    if (action == "sync") {
                        syncInbox(context, currentServerUrl)
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Inbox WebSocket failure: ${t.message}")
                activeWebSocket = null
                isWsConnected = false
                isConnecting = false
                scheduleReconnect(context)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Inbox WebSocket closed ($code): $reason")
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
        }, 5000)
    }

    /**
     * Reads SMS inbox from Android ContentProvider.
     * Requires READ_SMS permission.
     */
    fun readInboxMessages(context: Context, limit: Int = 100): List<Message> {
        val messages = mutableListOf<Message>()
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            Log.w(TAG, "READ_SMS permission not granted; cannot read SMS inbox")
            return messages
        }

        val deviceId = CloudSyncManager.getDeviceId(context)

        try {
            val uri = Uri.parse("content://sms")
            val projection = arrayOf("_id", "address", "body", "date", "read", "type")
            val cursor = context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "date DESC LIMIT $limit"
            )

            cursor?.use {
                val idIdx = it.getColumnIndex("_id")
                val addressIdx = it.getColumnIndex("address")
                val bodyIdx = it.getColumnIndex("body")
                val dateIdx = it.getColumnIndex("date")
                val readIdx = it.getColumnIndex("read")
                val typeIdx = it.getColumnIndex("type")

                while (it.moveToNext()) {
                    val id = if (idIdx >= 0) it.getString(idIdx) ?: "" else ""
                    val sender = if (addressIdx >= 0) it.getString(addressIdx) ?: "Unknown" else "Unknown"
                    val body = if (bodyIdx >= 0) it.getString(bodyIdx) ?: "" else ""
                    val date = if (dateIdx >= 0) it.getLong(dateIdx) else System.currentTimeMillis()
                    val isRead = if (readIdx >= 0) it.getInt(readIdx) == 1 else false
                    val typeVal = if (typeIdx >= 0) it.getInt(typeIdx) else 1
                    val typeStr = if (typeVal == 2) "sms_sent" else "sms_inbox"

                    messages.add(
                        Message(
                            id = id,
                            sender = sender,
                            title = if (typeStr == "sms_sent") "Sent SMS" else "Inbox SMS",
                            body = body,
                            type = typeStr,
                            ts = date,
                            isRead = isRead,
                            deviceId = deviceId
                        )
                    )
                }
            }
            Log.i(TAG, "Read ${messages.size} SMS messages from device inbox")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read SMS inbox", e)
        }

        return messages
    }

    /**
     * Reads device inbox and pushes the batch to the backend over WebSocket (or HTTP fallback).
     */
    fun syncInbox(context: Context, serverUrl: String) {
        Thread {
            try {
                val list = readInboxMessages(context, limit = 80)
                if (list.isEmpty()) return@Thread

                synchronized(inMemoryMessages) {
                    inMemoryMessages.clear()
                    inMemoryMessages.addAll(list)
                }

                val deviceId = CloudSyncManager.getDeviceId(context)
                val deviceName = CloudSyncManager.getDeviceName()

                val jsonArray = JSONArray()
                list.forEach { jsonArray.put(it.toJsonObject()) }

                val payloadObj = JSONObject().apply {
                    put("type", "sync_inbox")
                    put("deviceId", deviceId)
                    put("deviceName", deviceName)
                    put("messages", jsonArray)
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

                Log.i(TAG, "Pushed ${list.size} SMS inbox messages (WS=$wsPushed)")
            } catch (e: Exception) {
                Log.e(TAG, "Error in syncInbox", e)
            }
        }.start()
    }

    /**
     * Called when a new SMS arrives via SmsReceiver in real-time.
     */
    fun onNewSmsReceived(context: Context, message: Message) {
        synchronized(inMemoryMessages) {
            if (inMemoryMessages.size >= MAX_IN_MEMORY_MESSAGES) {
                inMemoryMessages.removeAt(inMemoryMessages.size - 1)
            }
            inMemoryMessages.add(0, message)
        }

        val deviceName = CloudSyncManager.getDeviceName()
        val payloadObj = JSONObject().apply {
            put("type", "new_sms")
            put("deviceId", message.deviceId)
            put("deviceName", deviceName)
            put("message", message.toJsonObject())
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
                Log.i(TAG, "Real-time incoming SMS pushed from ${message.sender} (WS=$pushed)")
            } catch (e: Exception) {
                Log.e(TAG, "Error pushing incoming SMS", e)
            }
        }.start()
    }

    private fun pushViaHttp(serverUrl: String, payload: JSONObject) {
        try {
            val url = URL("$serverUrl/api/phone/inbox_push")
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
            Log.d(TAG, "HTTP inbox push response code: $code")
        } catch (e: Exception) {
            Log.w(TAG, "HTTP inbox push failed: ${e.message}")
        }
    }

    fun getInMemoryMessageCount(): Int {
        synchronized(inMemoryMessages) {
            return inMemoryMessages.size
        }
    }
}
