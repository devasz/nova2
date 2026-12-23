import { decodeCbor, encodeCbor } from './cbor.js';
import { ScreenView, scalePoint } from './screenview.js';

const $ = (id) => document.getElementById(id);
const state = {
  token: sessionStorage.getItem('nova2.token') || '',
  view: 'devices',
  device: null,
  ws: null,
  seq: 0,
  timers: [],
};
const API = '/api/v1';

function headers() {
  return { Authorization: 'Bearer ' + state.token, 'Content-Type': 'application/json' };
}
async function api(path, opts = {}) {
  const res = await fetch(API + path, { ...opts, headers: headers() });
  if (!res.ok) throw new Error((await res.json().catch(() => ({}))).error || res.status);
  return res.status === 204 ? null : res.json().catch(() => null);
}
function poll(fn, ms) {
  const t = setInterval(() => state.token && fn().catch(console.warn), ms);
  state.timers.push(t);
  return fn().catch(console.warn);
}
function clearTimers() { state.timers.forEach(clearInterval); state.timers = []; }

// ---- Envelope assembly (no sig; panel frames are server-relayed, sig is agent→server only)
function envelope(t, p, extra = {}) {
  const e = {
    v: 2, t, seq: state.seq++, d: state.device?.deviceId || '',
    ts: Date.now(), n: crypto.randomUUID().replace(/-/g, '').slice(0, 16),
    cg: state.device?.routeGeneration ?? 0, cid: crypto.randomUUID().slice(0, 8),
    ...extra,
  };
  if (p !== undefined && p !== null) e.p = p;
  return encodeCbor(e);
}

// ---- Login
$('login-btn').onclick = () => {
  const tok = $('token-input').value.trim();
  if (!tok) return;
  sessionStorage.setItem('nova2.token', tok);
  state.token = tok;
  $('login-error').hidden = true;
  showView('devices');
  boot();
};

function boot() {
  clearTimers();
  poll(loadDevices, 3000);
  showView(state.view);
}

// ---- Views
function showView(name) {
  state.view = name;
  ['devices', 'detail', 'enrollments', 'audit'].forEach((v) => {
    $('view-' + v).hidden = v !== name;
  });
  if (name === 'enrollments') poll(loadEnrollments, 5000);
  if (name === 'audit') poll(loadAudit, 10000);
  if (name !== 'detail') closeWs();
}

async function loadDevices() {
  const rows = await api('/devices');
  const tb = $('device-rows');
  tb.innerHTML = '';
  for (const d of rows || []) {
    const tr = document.createElement('tr');
    tr.innerHTML = `<td>${d.model || ''}</td><td>${d.manufacturer || ''}</td>
      <td>${d.sdkInt ?? ''}</td>
      <td><span class="badge ${d.online ? 'on' : 'off'}">${d.online ? 'online' : 'offline'}</span></td>
      <td>${d.enrolled ? 'yes' : 'no'}</td>
      <td>${d.routeGeneration ?? 0}</td><td>${d.lastSeen || ''}</td>`;
    tr.onclick = () => openDevice(d);
    tb.appendChild(tr);
  }
}

// ---- Device detail + stream
function openDevice(d) {
  closeWs();
  state.device = d;
  $('detail-title').textContent = `${d.manufacturer || ''} ${d.model || ''} (${d.deviceId.slice(0, 8)})`;
  const canvas = $('screen');
  state.screen = new ScreenView(canvas, {
    getToken: () => state.token,
    screenshotUrl: `${API}/devices/${d.deviceId}/screenshot`,
  });
  $('codec-notice').textContent = state.screen.notice;
  state.screen.start();
  showView('detail');
  connectWs();
}

function wsUrl(id) {
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  return `${proto}://${location.host}/gw?role=panel&device=${id}`;
}

function connectWs() {
  if (!state.device) return;
  const ws = new WebSocket(wsUrl(state.device.deviceId), ['bearer', state.token]);
  ws.binaryType = 'arraybuffer';
  state.ws = ws;
  ws.onmessage = (ev) => {
    if (!(ev.data instanceof ArrayBuffer)) return;
    let frame;
    try { frame = decodeCbor(new Uint8Array(ev.data)); } catch { return; }
    onFrame(frame);
  };
  ws.onclose = () => { if (state.ws === ws) state.ws = null; };
}

function closeWs() {
  if (state.ws) { state.ws.close(); state.ws = null; }
  state.seq = 0;
}

function onFrame(frame) {
  if (!frame || frame.t !== 'stream.frame' || !frame.p) return;
  if (frame.p.b instanceof Uint8Array) {
    if (!state.codecReady) {
      // First keyframe: try configuring WebCodecs with default profile.
      state.codecReady = true;
      state.screen.configure().then((ok) => {
        state.codecReady = ok;
        if (!ok) { closeWs(); showNotice('WebCodecs configure failed — using screenshot fallback.'); }
      });
    }
    if (state.codecReady) state.screen.handleFrame(frame.p.b, !!frame.p.key);
  }
}

function showNotice(text) { $('codec-notice').textContent = text; }

function sendInput(p) {
  if (state.ws && state.ws.readyState === WebSocket.OPEN) {
    state.ws.send(envelope('input.cmd', p));
  } else {
    // Relay unavailable: send via HTTP command endpoint.
    api(`/devices/${state.device.deviceId}/command`, { method: 'POST', body: JSON.stringify(p) }).catch(showNotice);
  }
}

// ---- Input wiring
function deviceRes() {
  return state.device?.resolution || { w: 1080, h: 2400 };
}

let dragStart = null;
$('screen').addEventListener('pointerdown', (e) => {
  dragStart = { x: e.clientX, y: e.clientY };
});
$('screen').addEventListener('pointerup', (e) => {
  if (!state.device) return;
  const { w, h } = deviceRes();
  if (dragStart) {
    const dx = e.clientX - dragStart.x, dy = e.clientY - dragStart.y;
    if (Math.hypot(dx, dy) > 20) {
      const a = scalePoint(dragStart.x, dragStart.y, $('screen'), w, h);
      const b = scalePoint(e.clientX, e.clientY, $('screen'), w, h);
      sendInput({ kind: 'swipe', x1: a.x, y1: a.y, x2: b.x, y2: b.y, durMs: 300 });
    } else {
      const p = scalePoint(e.clientX, e.clientY, $('screen'), w, h);
      sendInput({ kind: 'tap', x: p.x, y: p.y, displayId: 0 });
    }
  }
  dragStart = null;
});
$('btn-back').onclick = () => sendInput({ kind: 'global', action: 'back' });
$('btn-home').onclick = () => sendInput({ kind: 'global', action: 'home' });
$('btn-recents').onclick = () => sendInput({ kind: 'global', action: 'recents' });
$('send-text').onclick = () => {
  const text = $('text-input').value;
  if (text) sendInput({ kind: 'text', text });
  $('text-input').value = '';
};
$('launch-app').onclick = () => {
  const pkg = $('pkg-input').value.trim();
  if (pkg) sendInput({ kind: 'app', pkg });
};
$('btn-stream-start').onclick = () => streamAction('start');
$('btn-stream-stop').onclick = () => streamAction('stop');

// ---- R10: generic command palette (POST /api/v1/devices/{id}/cmd)
async function sendCmd(type, p) {
  if (!state.device) return;
  try {
    await api(`/devices/${state.device.deviceId}/cmd`, {
      method: 'POST',
      body: JSON.stringify({ type, p: p || {} }),
    });
    showNotice(`cmd ${type} sent`);
  } catch (e) {
    showNotice(String(e));
  }
}
for (const b of document.querySelectorAll('[data-cmd]')) {
  b.onclick = () => {
    let p = {};
    try { p = b.dataset.p ? JSON.parse(b.dataset.p) : {}; } catch (_) {}
    sendCmd(b.dataset.cmd, p);
  };
}
$('send-cmd').onclick = () => {
  const t = $('cmd-type').value.trim();
  if (!t) return;
  let extra = {};
  try { extra = $('cmd-args').value ? JSON.parse($('cmd-args').value) : {}; } catch (_) {}
  sendCmd(t, extra.p || extra);
};
$('btn-detail-back').onclick = () => { closeWs(); showView('devices'); };

function streamAction(action) {
  api(`/devices/${state.device.deviceId}/stream`, {
    method: 'POST',
    body: JSON.stringify({ action, maxFps: 30, maxBitrateKbps: 4000 }),
  }).then(() => showNotice(action === 'start' ? 'Stream requested.' : 'Stream stopped.'))
    .catch(showNotice);
}

// ---- Enrollments
async function loadEnrollments() {
  const rows = await api('/enrollments?status=pending');
  const tb = $('enroll-rows');
  tb.innerHTML = '';
  for (const e of rows || []) {
    const tr = document.createElement('tr');
    tr.innerHTML = `<td>${e.id}</td><td>${e.deviceId}</td><td>${e.status}</td><td>${e.createdAt || ''}</td>`;
    for (const [label, action] of [['Approve', 'approve'], ['Deny', 'deny']]) {
      const td = document.createElement('td');
      const btn = document.createElement('button');
      btn.textContent = label;
      btn.onclick = () => api(`/enrollments/${e.id}/${action}`, { method: 'POST' })
        .then(loadEnrollments).catch(alert);
      td.appendChild(btn);
      tr.appendChild(td);
    }
    tb.appendChild(tr);
  }
}

// ---- Audit
async function loadAudit() {
  const rows = await api('/audit?limit=100');
  const tb = $('audit-rows');
  tb.innerHTML = '';
  for (const a of rows || []) {
    const tr = document.createElement('tr');
    tr.innerHTML = `<td>${a.ts}</td><td>${a.actor || ''}</td><td>${a.device || ''}</td>
      <td>${a.action || ''}</td><td>${JSON.stringify(a.detail || {})}</td>`;
    tb.appendChild(tr);
  }
}

// ---- Nav
$('nav-devices').onclick = () => showView('devices');
$('nav-enrollments').onclick = () => showView('enrollments');
$('nav-audit').onclick = () => showView('audit');
