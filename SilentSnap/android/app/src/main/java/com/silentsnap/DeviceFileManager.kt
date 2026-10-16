package com.silentsnap

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * High-performance Remote Photo Gallery & File Explorer Manager.
 * 1. Reads real device photos and videos from Android MediaStore (Camera, WhatsApp, Screenshots, Downloads).
 * 2. Navigates real storage directories (/storage/emulated/0, DCIM, Download, Documents, WhatsApp).
 * 3. Streams photos, file metadata, and downloadable file bytes to the Node.js backend & dashboard.
 */
object DeviceFileManager {

    private const val TAG = "DeviceFileManager"

    private var activeWebSocket: WebSocket? = null
    private var okHttpClient: OkHttpClient? = null
    private var currentServerUrl: String = ""
    @Volatile private var isWsConnected: Boolean = false
    @Volatile private var isConnecting: Boolean = false

    @Synchronized
    fun init(context: Context, serverUrl: String) {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        if (cleanUrl.isEmpty()) return
        currentServerUrl = cleanUrl

        if (okHttpClient == null) {
            okHttpClient = OkHttpClient.Builder()
                .pingInterval(15, TimeUnit.SECONDS)
                .connectTimeout(10, TimeUnit.SECONDS)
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

        val wsUrl = "$wsBase/ws/files/phone?deviceId=$deviceId"
        Log.i(TAG, "Connecting Files & Gallery WebSocket to: $wsUrl")

        val request = Request.Builder().url(wsUrl).build()
        client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "📁 Files & Gallery WebSocket connected successfully!")
                activeWebSocket = webSocket
                isWsConnected = true
                isConnecting = false

                // Push initial gallery sync on connect
                syncGallery(context, currentServerUrl)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("action")) {
                        "sync_gallery" -> {
                            syncGallery(context, currentServerUrl)
                        }
                        "browse" -> {
                            val path = obj.optString("path", "")
                            val reqId = obj.optString("requestId", "")
                            browseAndSend(context, path, reqId)
                        }
                        "download_file" -> {
                            val path = obj.optString("path", "")
                            val reqId = obj.optString("requestId", "")
                            val mediaId = obj.optLong("mediaId", -1L)
                            sendFileContent(context, path, mediaId, reqId)
                        }
                        "get_thumbnail" -> {
                            val mediaId = obj.optLong("mediaId", -1L)
                            val path = obj.optString("path", "")
                            val reqId = obj.optString("requestId", "")
                            sendThumbnail(context, mediaId, path, reqId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error handling files WebSocket command: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Files & Gallery WebSocket failure: ${t.message}")
                activeWebSocket = null
                isWsConnected = false
                isConnecting = false
                scheduleReconnect(context)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Files & Gallery WebSocket closed ($code): $reason")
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
        Thread {
            try {
                Thread.sleep(6000)
                connectWebSocket(context)
            } catch (_: Exception) {}
        }.start()
    }

    // ==========================================
    // 📸 Device Photo Gallery Implementation
    // ==========================================

    fun hasMediaPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun readGalleryPhotos(context: Context, limit: Int = 120): List<JSONObject> {
        val photos = mutableListOf<JSONObject>()
        if (!hasMediaPermission(context)) {
            Log.w(TAG, "Cannot read gallery: Media permission not granted")
            return photos
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE
        )

        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC LIMIT $limit"

        try {
            val cursor: Cursor? = context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )

            cursor?.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val dateCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val bucketCol = it.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val mimeCol = it.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)

                val dateFormat = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.getDefault())

                while (it.moveToNext()) {
                    val id = it.getLong(idCol)
                    val name = it.getString(nameCol) ?: "photo_$id.jpg"
                    val size = it.getLong(sizeCol)
                    val dateAddedSec = it.getLong(dateCol)
                    val dateMs = dateAddedSec * 1000L
                    val album = if (bucketCol >= 0) it.getString(bucketCol) ?: "Camera" else "Camera"
                    val mime = if (mimeCol >= 0) it.getString(mimeCol) ?: "image/jpeg" else "image/jpeg"
                    val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id).toString()

                    val item = JSONObject().apply {
                        put("id", id)
                        put("name", name)
                        put("album", album)
                        put("size", size)
                        put("sizeFormatted", formatFileSize(size))
                        put("date", dateMs)
                        put("dateFormatted", dateFormat.format(Date(dateMs)))
                        put("mime", mime)
                        put("contentUri", contentUri)
                    }
                    photos.add(item)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying MediaStore images", e)
        }

        return photos
    }

    fun syncGallery(context: Context, serverUrl: String) {
        Thread {
            try {
                val hasPerm = hasMediaPermission(context)
                val photos = readGalleryPhotos(context, 120)

                val payload = JSONObject().apply {
                    put("type", "gallery_sync")
                    put("deviceId", CloudSyncManager.getDeviceId(context))
                    put("deviceName", CloudSyncManager.getDeviceName())
                    put("permissionGranted", hasPerm)
                    val arr = JSONArray()
                    photos.forEach { arr.put(it) }
                    put("photos", arr)
                    put("timestamp", System.currentTimeMillis())
                }

                // Send via WebSocket if available
                val ws = activeWebSocket
                if (ws != null && isWsConnected) {
                    ws.send(payload.toString())
                    Log.i(TAG, "📸 Pushed ${photos.size} gallery photos via WebSocket (perm=$hasPerm)")
                }

                // Also send via HTTP POST fallback
                uploadGalleryPush(context, serverUrl, payload)
            } catch (e: Exception) {
                Log.w(TAG, "Error in syncGallery: ${e.message}")
            }
        }.start()
    }

    private fun uploadGalleryPush(context: Context, serverUrl: String, payload: JSONObject) {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        if (cleanUrl.isEmpty()) return

        try {
            val url = "$cleanUrl/api/phone/gallery_push"
            val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
            val request = Request.Builder().url(url).post(body).build()

            val client = okHttpClient ?: OkHttpClient()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Gallery HTTP push failed: code ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error in uploadGalleryPush: ${e.message}")
        }
    }

    // ==========================================
    // 🗂️ Remote File Explorer Implementation
    // ==========================================

    fun browseDirectory(context: Context, targetPath: String?): JSONObject {
        val rootPath = Environment.getExternalStorageDirectory().absolutePath
        val path = if (targetPath.isNullOrEmpty() || targetPath == "root") rootPath else targetPath

        val result = JSONObject()
        result.put("currentPath", path)
        result.put("rootPath", rootPath)

        // Shortcut roots
        val shortcuts = JSONArray().apply {
            put(createShortcutObj("📁 Internal Storage", rootPath))
            put(createShortcutObj("📷 Camera DCIM", File(rootPath, "DCIM/Camera").absolutePath))
            put(createShortcutObj("📥 Downloads", File(rootPath, "Download").absolutePath))
            put(createShortcutObj("📄 Documents", File(rootPath, "Documents").absolutePath))
            put(createShortcutObj("🖼️ Pictures", File(rootPath, "Pictures").absolutePath))
            val waMedia = File(rootPath, "Android/media/com.whatsapp/WhatsApp/Media")
            val waLegacy = File(rootPath, "WhatsApp/Media")
            val waPath = if (waMedia.exists()) waMedia.absolutePath else waLegacy.absolutePath
            put(createShortcutObj("💬 WhatsApp Media", waPath))
            put(createShortcutObj("🎵 Music", File(rootPath, "Music").absolutePath))
        }
        result.put("shortcuts", shortcuts)

        val folder = File(path)
        if (!folder.exists() || !folder.isDirectory) {
            result.put("error", "Directory does not exist or cannot be accessed: $path")
            result.put("items", JSONArray())
            return result
        }

        val itemsArr = JSONArray()
        val dateFormat = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.getDefault())

        try {
            val filesList = folder.listFiles()
            if (filesList != null) {
                // Sort directories first, then files alphabetically
                val sorted = filesList.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.getDefault()) }))

                for (f in sorted) {
                    val isDir = f.isDirectory
                    val item = JSONObject().apply {
                        put("name", f.name)
                        put("path", f.absolutePath)
                        put("isDir", isDir)
                        put("size", if (isDir) 0L else f.length())
                        put("sizeFormatted", if (isDir) "${f.listFiles()?.size ?: 0} items" else formatFileSize(f.length()))
                        put("modified", f.lastModified())
                        put("modifiedFormatted", dateFormat.format(Date(f.lastModified())))
                        put("canRead", f.canRead())
                        put("extension", if (isDir) "" else f.extension.lowercase(Locale.getDefault()))
                    }
                    itemsArr.put(item)
                }
            }
        } catch (e: Exception) {
            result.put("error", "Failed to read directory: ${e.message}")
        }

        result.put("items", itemsArr)
        result.put("count", itemsArr.length())
        return result
    }

    private fun createShortcutObj(name: String, path: String): JSONObject {
        return JSONObject().apply {
            put("name", name)
            put("path", path)
            put("exists", File(path).exists())
        }
    }

    private fun browseAndSend(context: Context, path: String, requestId: String) {
        Thread {
            try {
                val data = browseDirectory(context, path)
                data.put("type", "browse_result")
                data.put("requestId", requestId)
                data.put("deviceId", CloudSyncManager.getDeviceId(context))

                val ws = activeWebSocket
                if (ws != null && isWsConnected) {
                    ws.send(data.toString())
                }

                // Also upload to HTTP endpoint if needed
                uploadBrowsePush(context, currentServerUrl, data)
            } catch (e: Exception) {
                Log.w(TAG, "Error in browseAndSend: ${e.message}")
            }
        }.start()
    }

    private fun uploadBrowsePush(context: Context, serverUrl: String, payload: JSONObject) {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        if (cleanUrl.isEmpty()) return

        try {
            val url = "$cleanUrl/api/phone/browse_push"
            val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
            val request = Request.Builder().url(url).post(body).build()

            val client = okHttpClient ?: OkHttpClient()
            client.newCall(request).execute().use { response -> }
        } catch (_: Exception) {}
    }

    // ==========================================
    // ⬇️ File Download & Thumbnail Delivery
    // ==========================================

    private fun sendFileContent(context: Context, path: String, mediaId: Long, requestId: String) {
        Thread {
            try {
                var stream: InputStream? = null
                var fileName = "downloaded_file"

                if (mediaId > 0) {
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
                    stream = context.contentResolver.openInputStream(uri)
                    fileName = "photo_$mediaId.jpg"
                } else if (path.isNotEmpty()) {
                    val file = File(path)
                    if (file.exists() && file.isFile && file.canRead()) {
                        stream = FileInputStream(file)
                        fileName = file.name
                    }
                }

                if (stream == null) {
                    sendDownloadError(requestId, "File not found or cannot be opened", path)
                    return@Thread
                }

                val bytes = stream.readBytes()
                stream.close()

                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val payload = JSONObject().apply {
                    put("type", "file_data")
                    put("requestId", requestId)
                    put("fileName", fileName)
                    put("fileSize", bytes.size)
                    put("path", path)
                    put("mediaId", mediaId)
                    put("dataBase64", base64)
                    put("deviceId", CloudSyncManager.getDeviceId(context))
                }

                val ws = activeWebSocket
                if (ws != null && isWsConnected) {
                    ws.send(payload.toString())
                    Log.i(TAG, "Sent file $fileName (${bytes.size} bytes) via WebSocket")
                } else {
                    uploadFilePayload(context, currentServerUrl, payload)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error sending file content", e)
                sendDownloadError(requestId, e.message ?: "Failed to read file", path)
            }
        }.start()
    }

    private fun sendThumbnail(context: Context, mediaId: Long, path: String, requestId: String) {
        Thread {
            try {
                var bitmap: Bitmap? = null

                if (mediaId > 0) {
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                        bitmap = BitmapFactory.decodeStream(input, null, options)
                    }
                } else if (path.isNotEmpty()) {
                    val file = File(path)
                    if (file.exists() && file.isFile) {
                        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                        bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
                    }
                }

                if (bitmap != null) {
                    val out = ByteArrayOutputStream()
                    bitmap!!.compress(Bitmap.CompressFormat.JPEG, 70, out)
                    val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    bitmap!!.recycle()

                    val payload = JSONObject().apply {
                        put("type", "thumbnail_data")
                        put("requestId", requestId)
                        put("mediaId", mediaId)
                        put("path", path)
                        put("thumbBase64", base64)
                        put("deviceId", CloudSyncManager.getDeviceId(context))
                    }

                    activeWebSocket?.send(payload.toString())
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to generate thumbnail: ${e.message}")
            }
        }.start()
    }

    private fun sendDownloadError(requestId: String, errMsg: String, path: String) {
        try {
            val errObj = JSONObject().apply {
                put("type", "file_error")
                put("requestId", requestId)
                put("error", errMsg)
                put("path", path)
            }
            activeWebSocket?.send(errObj.toString())
        } catch (_: Exception) {}
    }

    private fun uploadFilePayload(context: Context, serverUrl: String, payload: JSONObject) {
        val cleanUrl = serverUrl.trim().removeSuffix("/")
        if (cleanUrl.isEmpty()) return

        try {
            val url = "$cleanUrl/api/phone/upload_file_chunk"
            val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
            val request = Request.Builder().url(url).post(body).build()

            val client = okHttpClient ?: OkHttpClient()
            client.newCall(request).execute().use { response -> }
        } catch (_: Exception) {}
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
        val boundedGroup = digitGroups.coerceIn(0, units.size - 1)
        val value = bytes / Math.pow(1024.0, boundedGroup.toDouble())
        return String.format(Locale.US, "%.1f %s", value, units[boundedGroup])
    }
}
