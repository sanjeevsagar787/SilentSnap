package com.silentsnap

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import java.io.*
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Embedded HTTP REST API & Web Dashboard Server.
 * Allows remote control of SilentSnap over Wi-Fi/LAN:
 * - Web Dashboard at http://<phone-ip>:8080
 * - REST API endpoints:
 *   - GET  /api/status
 *   - POST /api/refresh (or GET /api/refresh)
 *   - POST /api/snap (or GET /api/snap)
 *   - POST /api/autosnap/start (or GET /api/autosnap/start)
 *   - POST /api/autosnap/stop (or GET /api/autosnap/stop)
 *   - GET  /api/screenshot/latest
 */
object RemoteHttpServer {
    private const val TAG = "RemoteHttpServer"
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    var isRunning: Boolean = false
        private set
    var currentPort: Int = 8080
        private set
    private var appContext: Context? = null

    fun getLocalIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting IP", e)
        }
        return null
    }

    fun getServerUrl(): String? {
        if (!isRunning) return null
        val ip = getLocalIpAddress() ?: "localhost"
        return "http://$ip:$currentPort"
    }

    @Synchronized
    fun start(context: Context, port: Int = 8080): String {
        appContext = context.applicationContext
        if (isRunning && serverSocket != null && !serverSocket!!.isClosed) {
            return getServerUrl() ?: "http://localhost:$currentPort"
        }

        currentPort = port
        isRunning = true

        Thread {
            try {
                serverSocket = ServerSocket(port)
                Log.i(TAG, "Remote HTTP Server listening on port $port")
                while (isRunning && serverSocket != null && !serverSocket!!.isClosed) {
                    val clientSocket = serverSocket!!.accept()
                    executor.execute { handleClient(clientSocket) }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e(TAG, "Server socket exception", e)
                }
            } finally {
                isRunning = false
            }
        }.start()

        return getServerUrl() ?: "http://localhost:$port"
    }

    @Synchronized
    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        Log.i(TAG, "Remote HTTP Server stopped")
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val input = BufferedReader(InputStreamReader(socket.getInputStream()))
            val output = socket.getOutputStream()

            val requestLine = input.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return

            val method = parts[0].uppercase(Locale.ROOT)
            val fullPath = parts[1]
            val path = fullPath.substringBefore("?")

            if (method == "OPTIONS") {
                sendCorsResponse(output)
                socket.close()
                return
            }

            when {
                path == "/" || path == "/index.html" -> {
                    sendDashboardHtml(output)
                }
                path == "/api/status" -> {
                    sendJsonResponse(output, 200, buildStatusJson())
                }
                path == "/api/refresh" -> {
                    sendJsonResponse(output, 200, buildStatusJson())
                }
                path == "/api/snap" -> {
                    handleSnapRequest(output)
                }
                path == "/api/autosnap/start" -> {
                    val a11y = SilentSnapAccessibilityService.instance
                    if (a11y != null) {
                        a11y.startAutoSnap(5)
                        sendJsonResponse(output, 200, """{"success":true,"message":"Auto-snap started every 5s","isAutoSnapRunning":true}""")
                    } else {
                        sendJsonResponse(output, 400, """{"success":false,"error":"Accessibility Service not active"}""")
                    }
                }
                path == "/api/autosnap/stop" -> {
                    val count = SilentSnapAccessibilityService.instance?.stopAutoSnap() ?: 0
                    sendJsonResponse(output, 200, """{"success":true,"message":"Auto-snap stopped","capturedCount":$count,"isAutoSnapRunning":false}""")
                }
                path == "/api/screenshot/latest" -> {
                    sendLatestScreenshot(output)
                }
                else -> {
                    sendJsonResponse(output, 404, """{"error":"Endpoint not found","path":"$path"}""")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client", e)
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleSnapRequest(output: OutputStream) {
        val a11y = SilentSnapAccessibilityService.instance
        if (a11y == null) {
            sendJsonResponse(output, 400, """{"success":false,"error":"Accessibility Service not active"}""")
            return
        }

        val latch = CountDownLatch(1)
        var snapSuccess = false
        var savedPath: String? = null
        var errorMessage: String? = null

        a11y.takeSilentScreenshot { success, path, error ->
            snapSuccess = success
            savedPath = path
            errorMessage = error
            latch.countDown()
        }

        val completed = latch.await(6, TimeUnit.SECONDS)
        if (!completed) {
            sendJsonResponse(output, 504, """{"success":false,"error":"Screenshot capture timed out"}""")
            return
        }

        if (snapSuccess && savedPath != null) {
            val json = """{"success":true,"path":"$savedPath","imageUrl":"/api/screenshot/latest","timestamp":${System.currentTimeMillis()}}"""
            sendJsonResponse(output, 200, json)
        } else {
            val err = errorMessage ?: "Capture failed"
            sendJsonResponse(output, 500, """{"success":false,"error":"$err"}""")
        }
    }

    private fun buildStatusJson(): String {
        val a11yActive = SilentSnapAccessibilityService.isServiceRunning
        val autoSnapRunning = SilentSnapAccessibilityService.isAutoSnapRunning
        val autoSnapCount = SilentSnapAccessibilityService.autoSnapCount
        val lastCount = SilentSnapAccessibilityService.lastCompletedCount
        val lastPath = SilentSnapAccessibilityService.lastSavedPath ?: "None"
        val ip = getLocalIpAddress() ?: "Unknown"

        var isIconHidden = false
        var isBatteryIgnored = false
        appContext?.let { ctx ->
            try {
                val pm = ctx.packageManager
                val comp = ComponentName(ctx, "com.silentsnap.MainActivityAlias")
                isIconHidden = pm.getComponentEnabledSetting(comp) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } catch (_: Exception) {}

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pwr = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                    isBatteryIgnored = pwr.isIgnoringBatteryOptimizations(ctx.packageName)
                }
            } catch (_: Exception) {}
        }

        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        return """{
  "success": true,
  "deviceTime": "$timeStr",
  "deviceIp": "$ip",
  "serverPort": $currentPort,
  "accessibilityServiceActive": $a11yActive,
  "isAutoSnapRunning": $autoSnapRunning,
  "autoSnapCount": $autoSnapCount,
  "lastCompletedAutoSnapCount": $lastCount,
  "isAppIconHidden": $isIconHidden,
  "isBatteryOptimizationIgnored": $isBatteryIgnored,
  "lastSavedScreenshot": "$lastPath",
  "latestScreenshotUrl": "/api/screenshot/latest"
}""".trimIndent()
    }

    private fun sendLatestScreenshot(output: OutputStream) {
        val cacheFile = File(appContext?.cacheDir, "latest_screenshot.png")
        if (cacheFile.exists() && cacheFile.length() > 0) {
            val bytes = cacheFile.readBytes()
            val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: image/png\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.flush()
        } else {
            sendJsonResponse(output, 404, """{"error":"No screenshot captured yet. Take a screenshot first!"}""")
        }
    }

    private fun sendCorsResponse(output: OutputStream) {
        val response = "HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(response.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun sendJsonResponse(output: OutputStream, statusCode: Int, json: String) {
        val statusText = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            504 -> "Gateway Timeout"
            else -> "OK"
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $statusCode $statusText\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun sendDashboardHtml(output: OutputStream) {
        val html = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>SilentSnap Remote Dashboard & API</title>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    body {
      background: #0A0E1A;
      color: #ECEFF4;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
      padding: 24px;
      line-height: 1.5;
    }
    .container { max-width: 900px; margin: 0 auto; }
    header {
      display: flex;
      justify-content: space-between;
      align-items: center;
      padding-bottom: 20px;
      border-bottom: 1px solid #1E2640;
      margin-bottom: 24px;
      flex-wrap: wrap;
      gap: 12px;
    }
    .brand { display: flex; align-items: center; gap: 12px; }
    .brand-icon { font-size: 36px; }
    .brand-title { font-size: 24px; font-weight: 800; letter-spacing: 0.5px; }
    .brand-sub { font-size: 13px; color: #90A4AE; }
    .badge {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 6px 14px;
      border-radius: 20px;
      font-size: 12px;
      font-weight: 700;
      background: rgba(0, 230, 118, 0.15);
      color: #00E676;
      border: 1px solid rgba(0, 230, 118, 0.3);
    }
    .grid {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
      gap: 16px;
      margin-bottom: 24px;
    }
    .card {
      background: #12182A;
      border: 1px solid #1E2640;
      border-radius: 14px;
      padding: 16px;
    }
    .card-label { font-size: 11px; text-transform: uppercase; color: #78909C; font-weight: 700; letter-spacing: 1px; }
    .card-value { font-size: 18px; font-weight: 700; margin-top: 6px; color: #FFFFFF; }
    .card-value.active { color: #00E676; }
    .card-value.warn { color: #FF9800; }
    .card-value.danger { color: #FF5252; }
    .card-sub { font-size: 12px; color: #90A4AE; margin-top: 4px; }
    
    .actions-panel {
      background: #141B30;
      border: 1px solid #232E50;
      border-radius: 16px;
      padding: 20px;
      margin-bottom: 24px;
    }
    .panel-title { font-size: 16px; font-weight: 700; margin-bottom: 14px; color: #ECEFF4; }
    .button-group { display: flex; flex-wrap: wrap; gap: 12px; }
    button {
      background: #2563EB;
      color: #FFFFFF;
      border: none;
      padding: 12px 20px;
      border-radius: 10px;
      font-size: 14px;
      font-weight: 700;
      cursor: pointer;
      transition: all 0.2s ease;
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }
    button:hover { filter: brightness(1.15); transform: translateY(-1px); }
    button:active { transform: translateY(0); }
    button.btn-refresh { background: #3B82F6; }
    button.btn-snap { background: #10B981; }
    button.btn-autosnap { background: #8B5CF6; }
    button.btn-stop { background: #EF4444; }

    .preview-card {
      background: #12182A;
      border: 1px solid #1E2640;
      border-radius: 16px;
      padding: 20px;
      margin-bottom: 24px;
      text-align: center;
    }
    .preview-container {
      margin-top: 14px;
      background: #0A0E1A;
      border: 1px dashed #2A3656;
      border-radius: 12px;
      min-height: 250px;
      display: flex;
      align-items: center;
      justify-content: center;
      overflow: hidden;
      position: relative;
    }
    .preview-img {
      max-width: 100%;
      max-height: 500px;
      border-radius: 8px;
      object-fit: contain;
    }
    .toast {
      position: fixed;
      bottom: 24px;
      right: 24px;
      padding: 12px 20px;
      border-radius: 10px;
      background: #10B981;
      color: #FFFFFF;
      font-weight: 700;
      font-size: 13px;
      box-shadow: 0 10px 25px rgba(0,0,0,0.5);
      opacity: 0;
      transform: translateY(20px);
      transition: all 0.3s ease;
      pointer-events: none;
      z-index: 100;
    }
    .toast.show { opacity: 1; transform: translateY(0); }
    pre {
      background: #0A0E1A;
      padding: 12px;
      border-radius: 8px;
      overflow-x: auto;
      font-size: 12px;
      color: #69F0AE;
      border: 1px solid #1A233A;
      margin-top: 8px;
    }
  </style>
</head>
<body>
  <div class="container">
    <header>
      <div class="brand">
        <span class="brand-icon">📸</span>
        <div>
          <div class="brand-title">SilentSnap Remote Dashboard</div>
          <div class="brand-sub">Real-Time Wireless Control & REST API</div>
        </div>
      </div>
      <div class="badge" id="connBadge">● Device Online</div>
    </header>

    <div class="grid">
      <div class="card">
        <div class="card-label">Accessibility Engine</div>
        <div class="card-value" id="valA11y">Checking…</div>
        <div class="card-sub">Core screenshot engine</div>
      </div>
      <div class="card">
        <div class="card-label">Auto-Snap (5s Loop)</div>
        <div class="card-value" id="valAutoSnap">Checking…</div>
        <div class="card-sub" id="subAutoSnap">0 captures</div>
      </div>
      <div class="card">
        <div class="card-label">Stealth Mode</div>
        <div class="card-value" id="valStealth">Checking…</div>
        <div class="card-sub">Launcher icon visibility</div>
      </div>
      <div class="card">
        <div class="card-label">Battery Exemption</div>
        <div class="card-value" id="valBattery">Checking…</div>
        <div class="card-sub">Background survival mode</div>
      </div>
    </div>

    <div class="actions-panel">
      <div class="panel-title">⚡ Remote Actions</div>
      <div class="button-group">
        <button class="btn-refresh" onclick="refreshApp()">🔄 Refresh App / Sync State</button>
        <button class="btn-snap" onclick="takeRemoteSnap()">📸 Take Screenshot Now</button>
        <button class="btn-autosnap" onclick="startAutoSnap()">🔁 Start 5s Auto-Snap</button>
        <button class="btn-stop" onclick="stopAutoSnap()">🛑 Stop Auto-Snap</button>
        <a id="downloadLink" href="/api/screenshot/latest" download="silentsnap.png" style="text-decoration:none;">
          <button style="background:#4B5563;">⬇️ Download Full PNG</button>
        </a>
      </div>
    </div>

    <div class="preview-card">
      <div class="panel-title" style="display:flex; justify-content:space-between; align-items:center;">
        <span>🖼️ Latest Screenshot Preview</span>
        <button onclick="reloadPreview()" style="padding:6px 14px; font-size:12px; background:#1F2937;">🔄 Reload Image</button>
      </div>
      <div class="preview-container" id="previewBox">
        <img id="previewImg" class="preview-img" src="/api/screenshot/latest" alt="Screenshot Preview" onerror="onImgError()" onload="onImgLoad()" />
        <div id="noImgNotice" style="display:none; color:#78909C; font-size:13px;">No screenshot captured yet. Tap "Take Screenshot Now" above!</div>
      </div>
      <div style="margin-top:10px; font-size:12px; color:#90A4AE;" id="lastSavedPathText">Path: Loading…</div>
    </div>

    <div class="card" style="margin-bottom:24px;">
      <div class="card-label">🌐 Developer REST API Quick Reference</div>
      <div style="font-size:13px; color:#90A4AE; margin-top:8px;">Trigger captures, refresh state, or fetch screenshots from bash scripts, Python, curl, or Postman:</div>
      <pre># 1. Take a screenshot remotely
curl -X POST http://${getLocalIpAddress() ?: "phone-ip"}:$currentPort/api/snap

# 2. Refresh app status
curl http://${getLocalIpAddress() ?: "phone-ip"}:$currentPort/api/refresh

# 3. Download the latest screenshot
curl http://${getLocalIpAddress() ?: "phone-ip"}:$currentPort/api/screenshot/latest --output screenshot.png</pre>
    </div>
  </div>

  <div id="toast" class="toast">Action completed!</div>

  <script>
    function showToast(msg, isError) {
      const t = document.getElementById('toast');
      t.innerText = msg;
      t.style.background = isError ? '#EF4444' : '#10B981';
      t.classList.add('show');
      setTimeout(() => t.classList.remove('show'), 3000);
    }

    function onImgError() {
      document.getElementById('previewImg').style.display = 'none';
      document.getElementById('noImgNotice').style.display = 'block';
    }

    function onImgLoad() {
      document.getElementById('previewImg').style.display = 'block';
      document.getElementById('noImgNotice').style.display = 'none';
    }

    function reloadPreview() {
      const img = document.getElementById('previewImg');
      img.src = '/api/screenshot/latest?t=' + Date.now();
    }

    async function refreshApp() {
      try {
        const res = await fetch('/api/refresh', { method: 'POST' });
        const data = await res.json();
        updateUI(data);
        showToast('App status refreshed successfully! ✅');
      } catch (e) {
        showToast('Failed to refresh app: ' + e.message, true);
      }
    }

    async function takeRemoteSnap() {
      showToast('Capturing screen remotely… 📸');
      try {
        const res = await fetch('/api/snap', { method: 'POST' });
        const data = await res.json();
        if (data.success) {
          showToast('Screenshot captured & saved! ✅');
          reloadPreview();
          refreshApp();
        } else {
          showToast('Error: ' + (data.error || 'Failed to capture'), true);
        }
      } catch (e) {
        showToast('Error: ' + e.message, true);
      }
    }

    async function startAutoSnap() {
      try {
        const res = await fetch('/api/autosnap/start', { method: 'POST' });
        const data = await res.json();
        if (data.success) {
          showToast('Auto-snap loop started! (Every 5s) 🔁');
          refreshApp();
        } else {
          showToast('Error: ' + data.error, true);
        }
      } catch (e) {
        showToast('Error: ' + e.message, true);
      }
    }

    async function stopAutoSnap() {
      try {
        const res = await fetch('/api/autosnap/stop', { method: 'POST' });
        const data = await res.json();
        showToast('Auto-snap stopped! Saved ' + (data.capturedCount || 0) + ' captures.');
        refreshApp();
      } catch (e) {
        showToast('Error: ' + e.message, true);
      }
    }

    function updateUI(data) {
      const a11yEl = document.getElementById('valA11y');
      a11yEl.innerText = data.accessibilityServiceActive ? 'ACTIVE ✅' : 'DISABLED ❌';
      a11yEl.className = 'card-value ' + (data.accessibilityServiceActive ? 'active' : 'danger');

      const autoEl = document.getElementById('valAutoSnap');
      autoEl.innerText = data.isAutoSnapRunning ? 'RUNNING 🔁' : 'IDLE';
      autoEl.className = 'card-value ' + (data.isAutoSnapRunning ? 'warn' : '');
      document.getElementById('subAutoSnap').innerText = (data.autoSnapCount || 0) + ' captures in loop';

      const stealthEl = document.getElementById('valStealth');
      stealthEl.innerText = data.isAppIconHidden ? 'HIDDEN 🕶️' : 'VISIBLE';
      stealthEl.className = 'card-value ' + (data.isAppIconHidden ? 'warn' : '');

      const battEl = document.getElementById('valBattery');
      battEl.innerText = data.isBatteryOptimizationIgnored ? 'UNRESTRICTED 🔋' : 'OPTIMIZED';
      battEl.className = 'card-value ' + (data.isBatteryOptimizationIgnored ? 'active' : '');

      document.getElementById('lastSavedPathText').innerText = 'Last Saved: ' + (data.lastSavedScreenshot || 'None');
    }

    // Auto poll every 4 seconds
    setInterval(async () => {
      try {
        const res = await fetch('/api/status');
        const data = await res.json();
        updateUI(data);
      } catch (_) {}
    }, 4000);

    // Initial load
    fetch('/api/status').then(r => r.json()).then(updateUI).catch(() => {});
  </script>
</body>
</html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }
}
