import {
  AKEY_ACTION_DOWN,
  AKEY_ACTION_UP,
  AKEYCODE_APP_SWITCH,
  AKEYCODE_HOME,
  AKEYCODE_POWER,
  AKEYCODE_VOLUME_DOWN,
  AKEYCODE_VOLUME_UP,
  AMOTION_ACTION_CANCEL,
  AMOTION_ACTION_DOWN,
  AMOTION_ACTION_MOVE,
  AMOTION_ACTION_UP,
  KEY_CODE_MAP,
  WS_CHAN_AUDIO,
  WS_CHAN_VIDEO,
  encodeBackOrScreenOn,
  encodeExpandNotificationPanel,
  encodeGetClipboard,
  encodeKeycode,
  encodeRotateDevice,
  encodeScroll,
  encodeSetClipboard,
  encodeSetDisplayPower,
  encodeText,
  encodeTouch,
  eventMetaState
} from './scrcpy-control.js';
import { VideoPlayer } from './video-player.js';
import { AudioPlayer } from './audio-player.js';

const PACKET_FLAG_CONFIG = 1n << 63n;
const PACKET_FLAG_KEY_FRAME = 1n << 62n;
const PTS_MASK = ~(PACKET_FLAG_CONFIG | PACKET_FLAG_KEY_FRAME);

const statusDot = document.getElementById('status-dot');
const statusDevice = document.getElementById('status-device');
const statusMode = document.getElementById('status-mode');
const statusRes = document.getElementById('status-res');
const statusFps = document.getElementById('status-fps');
const statusRtt = document.getElementById('status-rtt');
const waitingOverlay = document.getElementById('waiting-overlay');
const waitingText = document.getElementById('waiting-text');

const httpBanner = document.getElementById('http-banner');
const btnWebCodecsHelp = document.getElementById('btn-webcodecs-help');
const btnSwitchHttps = document.getElementById('btn-switch-https');
const btnDismissBanner = document.getElementById('btn-dismiss-banner');
const webCodecsModal = document.getElementById('webcodecs-modal');
const btnWebCodecsClose = document.getElementById('btn-webcodecs-close');

const pinOverlay = document.getElementById('pin-overlay');
const pinForm = document.getElementById('pin-form');
const pinInput = document.getElementById('pin-input');
const pinError = document.getElementById('pin-error');

const clipboardModal = document.getElementById('clipboard-modal');
const clipboardText = document.getElementById('clipboard-text');

const btnScreenToggle = document.getElementById('btn-screen-toggle');
const btnAudioToggle = document.getElementById('btn-audio-toggle');

const canvas = document.getElementById('video-canvas');
const videoEl = document.getElementById('video-el');
const audioEl = document.getElementById('audio-el');

const videoPlayer = new VideoPlayer(canvas, videoEl, (stats) => {
  statusMode.textContent = stats.mode;
  if (stats.width && stats.height) {
    statusRes.textContent = `${stats.width}×${stats.height}`;
  }
  statusFps.textContent = `${stats.fps} fps`;
});
const audioPlayer = new AudioPlayer(audioEl);

let ws = null;
let token = null;
let serverInfo = null;
let screenOn = true;
let audioMuted = true;
let clipSeq = 1n;
let pingTimer = null;
let keyframeNudgeTimer = null;
let receivedVideoFrame = false;

function sendCtrl(bytes) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(bytes);
  }
}

function sendKeyTap(keycode) {
  sendCtrl(encodeKeycode(AKEY_ACTION_DOWN, keycode, 0, 0));
  sendCtrl(encodeKeycode(AKEY_ACTION_UP, keycode, 0, 0));
}

function parseMediaFrame(buffer) {
  const bytes = new Uint8Array(buffer);
  if (bytes.length < 13) return null;
  const channel = bytes[0];
  const dv = new DataView(buffer, 1, 12);
  const ptsAndFlags = dv.getBigUint64(0, false);
  const isConfig = (ptsAndFlags & PACKET_FLAG_CONFIG) !== 0n;
  const isKeyFrame = !isConfig && (ptsAndFlags & PACKET_FLAG_KEY_FRAME) !== 0n;
  const ptsUs = isConfig ? 0n : (ptsAndFlags & PTS_MASK);
  const payload = bytes.subarray(13);
  return { channel, ptsUs, isConfig, isKeyFrame, payload };
}

function connectWs() {
  if (ws) {
    try { ws.close(); } catch {}
    ws = null;
  }
  clearInterval(pingTimer);
  clearTimeout(keyframeNudgeTimer);
  receivedVideoFrame = false;

  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const qs = token ? `?token=${encodeURIComponent(token)}` : '';
  const url = `${proto}//${location.host}/ws${qs}`;

  statusDot.className = 'dot';
  statusDevice.textContent = 'Connecting…';
  waitingOverlay.classList.remove('hidden');
  waitingText.textContent = 'Connecting to phone…';

  ws = new WebSocket(url);
  ws.binaryType = 'arraybuffer';

  ws.addEventListener('open', () => {
    statusDot.className = 'dot ok';
    waitingText.textContent = 'Starting scrcpy stream…';
    pingTimer = setInterval(() => {
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'ping', t: performance.now() }));
      }
    }, 2000);
    keyframeNudgeTimer = setTimeout(() => {
      if (!receivedVideoFrame && ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'request_keyframe' }));
      }
    }, 1500);
  });

  ws.addEventListener('message', (ev) => {
    if (typeof ev.data === 'string') {
      handleJson(ev.data);
      return;
    }
    const frame = parseMediaFrame(ev.data);
    if (!frame) return;
    if (frame.channel === WS_CHAN_VIDEO) {
      receivedVideoFrame = true;
      clearTimeout(keyframeNudgeTimer);
      waitingOverlay.classList.add('hidden');
      videoPlayer.handlePacket(frame.payload, frame.ptsUs, frame.isConfig, frame.isKeyFrame);
    } else if (frame.channel === WS_CHAN_AUDIO) {
      audioPlayer.handlePacket(frame.payload, frame.ptsUs, frame.isConfig);
    }
  });

  ws.addEventListener('close', (ev) => {
    clearInterval(pingTimer);
    clearTimeout(keyframeNudgeTimer);
    statusDot.className = 'dot err';
    statusDevice.textContent = 'Disconnected';
    waitingOverlay.classList.remove('hidden');
    waitingText.textContent = ev.code === 1000 ? 'Disconnected' : 'Connection lost — click ⟳ to reconnect';
  });

  ws.addEventListener('error', () => {
    statusDot.className = 'dot err';
  });
}

function handleJson(raw) {
  let msg;
  try { msg = JSON.parse(raw); } catch { return; }

  switch (msg.type) {
    case 'hello':
      statusDevice.textContent = msg.deviceName || 'Android';
      if (msg.width && msg.height) {
        videoPlayer.setServerSize(msg.width, msg.height);
        statusRes.textContent = `${msg.width}×${msg.height}`;
      }
      if (msg.clipboard) clipboardText.value = msg.clipboard;
      if (msg.audioEnabled === false) {
        btnAudioToggle.title = 'Audio unavailable on device';
      }
      break;
    case 'video_size':
      videoPlayer.setServerSize(msg.width, msg.height);
      statusRes.textContent = `${msg.width}×${msg.height}`;
      break;
    case 'clipboard':
      clipboardText.value = msg.text || '';
      break;
    case 'pong':
      if (typeof msg.t === 'number') {
        statusRtt.textContent = `${Math.round(performance.now() - msg.t)} ms`;
      }
      break;
    case 'error':
      waitingOverlay.classList.remove('hidden');
      waitingText.textContent = msg.message || 'Stream error';
      break;
    case 'audio_status':
      btnAudioToggle.classList.toggle('muted-unavailable', !msg.enabled);
      break;
  }
}

// Pointer / multi-touch mapping
const activePointers = new Set();

function pointerToDevice(e) {
  const r = videoPlayer.getDisplayRect();
  const x = Math.max(0, Math.min(r.sourceWidth, ((e.clientX - r.left) / r.width) * r.sourceWidth));
  const y = Math.max(0, Math.min(r.sourceHeight, ((e.clientY - r.top) / r.height) * r.sourceHeight));
  return { x, y, w: r.sourceWidth, h: r.sourceHeight };
}

function attachInput(el) {
  el.addEventListener('contextmenu', (e) => e.preventDefault());

  el.addEventListener('pointerdown', (e) => {
    e.preventDefault();
    el.focus?.();
    if (e.button === 2) {
      sendCtrl(encodeBackOrScreenOn(AKEY_ACTION_DOWN));
      sendCtrl(encodeBackOrScreenOn(AKEY_ACTION_UP));
      return;
    }
    if (e.button === 1) {
      sendKeyTap(AKEYCODE_HOME);
      return;
    }
    try { el.setPointerCapture(e.pointerId); } catch {}
    activePointers.add(e.pointerId);
    const p = pointerToDevice(e);
    sendCtrl(encodeTouch(AMOTION_ACTION_DOWN, e.pointerId, p.x, p.y, p.w, p.h, e.pressure || 1.0, 0, 0));
  });

  el.addEventListener('pointermove', (e) => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    const p = pointerToDevice(e);
    sendCtrl(encodeTouch(AMOTION_ACTION_MOVE, e.pointerId, p.x, p.y, p.w, p.h, e.pressure || 1.0, 0, 0));
  });

  const endPointer = (e, cancel) => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    activePointers.delete(e.pointerId);
    const p = pointerToDevice(e);
    sendCtrl(encodeTouch(cancel ? AMOTION_ACTION_CANCEL : AMOTION_ACTION_UP, e.pointerId, p.x, p.y, p.w, p.h, 0, 0, 0));
  };

  el.addEventListener('pointerup', (e) => endPointer(e, false));
  el.addEventListener('pointercancel', (e) => endPointer(e, true));

  el.addEventListener('wheel', (e) => {
    e.preventDefault();
    const p = pointerToDevice(e);
    const h = -Math.sign(e.deltaX) * Math.min(4, Math.abs(e.deltaX) / 40);
    const v = -Math.sign(e.deltaY) * Math.min(4, Math.abs(e.deltaY) / 40);
    sendCtrl(encodeScroll(p.x, p.y, p.w, p.h, h, v, 0));
  }, { passive: false });
}

attachInput(canvas);
attachInput(videoEl);

// Keyboard mapping
window.addEventListener('keydown', (e) => {
  if (
    !pinOverlay.classList.contains('hidden') ||
    !clipboardModal.classList.contains('hidden') ||
    !webCodecsModal.classList.contains('hidden')
  ) return;
  if (!ws || ws.readyState !== WebSocket.OPEN) return;

  const meta = eventMetaState(e);
  const kc = KEY_CODE_MAP[e.code];
  if (kc) {
    // Allow Ctrl+V / Ctrl+C browser shortcuts inside clipboard modal only
    e.preventDefault();
    sendCtrl(encodeKeycode(AKEY_ACTION_DOWN, kc, e.repeat ? 1 : 0, meta));
    return;
  }
  if (e.key && e.key.length === 1 && !e.ctrlKey && !e.metaKey) {
    e.preventDefault();
    sendCtrl(encodeText(e.key));
  }
});

window.addEventListener('keyup', (e) => {
  if (
    !pinOverlay.classList.contains('hidden') ||
    !clipboardModal.classList.contains('hidden') ||
    !webCodecsModal.classList.contains('hidden')
  ) return;
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  const kc = KEY_CODE_MAP[e.code];
  if (kc) {
    e.preventDefault();
    sendCtrl(encodeKeycode(AKEY_ACTION_UP, kc, 0, eventMetaState(e)));
  }
});

// Toolbar actions
document.getElementById('toolbar').addEventListener('click', (e) => {
  const btn = e.target.closest('button[data-action]');
  if (!btn) return;
  switch (btn.dataset.action) {
    case 'back':
      sendCtrl(encodeBackOrScreenOn(AKEY_ACTION_DOWN));
      sendCtrl(encodeBackOrScreenOn(AKEY_ACTION_UP));
      break;
    case 'home':
      sendKeyTap(AKEYCODE_HOME);
      break;
    case 'recents':
      sendKeyTap(AKEYCODE_APP_SWITCH);
      break;
    case 'power':
      sendKeyTap(AKEYCODE_POWER);
      break;
    case 'vol-up':
      sendKeyTap(AKEYCODE_VOLUME_UP);
      break;
    case 'vol-down':
      sendKeyTap(AKEYCODE_VOLUME_DOWN);
      break;
    case 'rotate':
      sendCtrl(encodeRotateDevice());
      break;
    case 'notif':
      sendCtrl(encodeExpandNotificationPanel());
      break;
    case 'screen-toggle':
      screenOn = !screenOn;
      sendCtrl(encodeSetDisplayPower(screenOn));
      btnScreenToggle.textContent = screenOn ? 'Scr Off' : 'Scr On';
      btnScreenToggle.classList.toggle('active', !screenOn);
      break;
    case 'audio-toggle':
      audioMuted = !audioMuted;
      audioPlayer.setMuted(audioMuted);
      btnAudioToggle.textContent = audioMuted ? 'Muted' : 'Audio On';
      btnAudioToggle.classList.toggle('active', !audioMuted);
      break;
    case 'clipboard':
      clipboardModal.classList.remove('hidden');
      break;
    case 'fullscreen':
      if (!document.fullscreenElement) {
        document.documentElement.requestFullscreen?.().catch(() => {});
      } else {
        document.exitFullscreen?.().catch(() => {});
      }
      break;
    case 'reconnect':
      connectWs();
      break;
  }
});

// Clipboard modal
document.getElementById('btn-clip-pull').addEventListener('click', () => {
  sendCtrl(encodeGetClipboard(0));
});
document.getElementById('btn-clip-send').addEventListener('click', () => {
  sendCtrl(encodeSetClipboard(clipSeq++, false, clipboardText.value));
});
document.getElementById('btn-clip-paste').addEventListener('click', () => {
  sendCtrl(encodeSetClipboard(clipSeq++, true, clipboardText.value));
  clipboardModal.classList.add('hidden');
});
document.getElementById('btn-clip-close').addEventListener('click', () => {
  clipboardModal.classList.add('hidden');
});

// PIN form
pinForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  pinError.classList.add('hidden');
  const pin = pinInput.value.trim();
  try {
    const res = await fetch('/api/auth', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ pin })
    });
    const data = await res.json();
    if (!res.ok) {
      pinError.textContent = res.status === 429 ? 'Too many attempts. Wait 30s.' : 'Invalid PIN.';
      pinError.classList.remove('hidden');
      return;
    }
    token = data.token;
    sessionStorage.setItem('scrcpyweb_token', token);
    pinOverlay.classList.add('hidden');
    connectWs();
  } catch {
    pinError.textContent = 'Network error.';
    pinError.classList.remove('hidden');
  }
});

// Plain HTTP banner & WebCodecs helper modal
btnDismissBanner.addEventListener('click', () => {
  httpBanner.classList.add('hidden');
  document.body.classList.remove('has-banner');
});
btnWebCodecsHelp.addEventListener('click', () => {
  webCodecsModal.classList.remove('hidden');
});
btnWebCodecsClose.addEventListener('click', () => {
  webCodecsModal.classList.add('hidden');
});
btnSwitchHttps.addEventListener('click', () => {
  const port = serverInfo?.httpsPort || 8443;
  const qs = token ? `?token=${encodeURIComponent(token)}` : '';
  location.href = `https://${location.hostname}:${port}/${qs}`;
});

webCodecsModal.addEventListener('click', async (e) => {
  const btn = e.target.closest('button[data-copy]');
  if (!btn) return;
  const target = document.getElementById(btn.dataset.copy);
  if (!target) return;
  try {
    await navigator.clipboard.writeText(target.textContent);
    const prev = btn.textContent;
    btn.textContent = 'Copied';
    setTimeout(() => { btn.textContent = prev; }, 1200);
  } catch {
    // Fallback selection
    const range = document.createRange();
    range.selectNodeContents(target);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
  }
});

function populateWebCodecsModal() {
  const host = location.hostname;
  const httpPort = serverInfo?.httpPort || (location.port || 8080);
  const origin = `http://${host}:${httpPort}`;
  document.getElementById('cmd-node-relay').textContent =
    `node -e "const n=require('net');n.createServer(s=>{const u=n.connect(${httpPort},'${host}');s.pipe(u);u.pipe(s);s.on('error',()=>{});u.on('error',()=>{});}).listen(${httpPort},'127.0.0.1')"`;
  document.getElementById('cmd-adb-fwd').textContent = `adb forward tcp:${httpPort} tcp:${httpPort}`;
  document.getElementById('url-localhost').textContent = `http://localhost:${httpPort}`;
  document.getElementById('cmd-http-origin').textContent = origin;
}

async function bootstrap() {
  const params = new URLSearchParams(location.search);
  const urlToken = params.get('token');
  if (urlToken) {
    token = urlToken;
    sessionStorage.setItem('scrcpyweb_token', token);
    history.replaceState(null, '', location.pathname);
  } else {
    token = sessionStorage.getItem('scrcpyweb_token');
  }

  try {
    const res = await fetch('/api/info');
    serverInfo = await res.json();
  } catch {
    serverInfo = { requirePin: true, isHttps: location.protocol === 'https:', httpsPort: 8443, httpPort: 8080 };
  }

  populateWebCodecsModal();

  if (!window.isSecureContext && serverInfo.httpsPort) {
    httpBanner.classList.remove('hidden');
    document.body.classList.add('has-banner');
  }

  if (!serverInfo.requirePin || token) {
    connectWs();
  } else {
    pinOverlay.classList.remove('hidden');
    pinInput.focus();
  }
}

bootstrap();
