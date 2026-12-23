// e2e/rat.mjs — RAT feature e2e: panel WS listener + /cmd assertions.
import { decodeCbor } from '../panel/cbor.js';

const API = process.env.NOVA2_API || 'http://127.0.0.1:8080';
const TOKEN = process.env.NOVA2_OPERATOR_TOKEN || 'dev-operator-token';
const DIAG = process.argv.includes('--diag');

async function api(path, opts = {}) {
  const r = await fetch(API + path, {
    ...opts,
    headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json', ...(opts.headers || {}) },
  });
  const txt = await r.text();
  if (!r.ok) throw new Error(`HTTP ${r.status} ${path}: ${txt}`);
  try { return JSON.parse(txt); } catch { return txt; }
}

const devices = await api('/api/v1/devices');
const dev = (devices || []).find((d) => d.online) || (devices || [])[0];
if (!dev) { console.error('no device'); process.exit(1); }
const devId = dev.deviceId;
console.log('device', devId, 'online', dev.online);

const wsUrl = API.replace(/^http/, 'ws') + `/gw?role=panel&device=${devId}`;
const ws = new WebSocket(wsUrl, ['bearer', TOKEN]);
ws.binaryType = 'arraybuffer';

const waiters = [];
ws.onmessage = (ev) => {
  if (!(ev.data instanceof ArrayBuffer)) return;
  let f;
  try { f = decodeCbor(new Uint8Array(ev.data)); } catch { return; }
  if (DIAG) console.log('FRAME', f.t, JSON.stringify(Object.keys(f.p || {})), f.cid || '');
  for (let i = waiters.length - 1; i >= 0; i--) {
    if (waiters[i].match(f)) { const w = waiters.splice(i, 1)[0]; w.done(f); }
  }
};
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });

function waitFor(match, timeoutMs = 6000, label = '') {
  return new Promise((resolve, reject) => {
    const w = { match, done: (f) => { clearTimeout(t); resolve(f); } };
    const t = setTimeout(() => {
      const i = waiters.indexOf(w);
      if (i >= 0) waiters.splice(i, 1);
      reject(new Error('timeout waiting ' + label));
    }, timeoutMs);
    waiters.push(w);
  });
}

const cmd = (type, p = {}) => api(`/api/v1/devices/${devId}/cmd`, { method: 'POST', body: JSON.stringify({ type, p }) });

if (DIAG) {
  await api(`/api/v1/devices/${devId}/stream`, { method: 'POST', body: JSON.stringify({ action: 'start', maxFps: 5, maxBitrateKbps: 1000 }) });
  await new Promise((r) => setTimeout(r, 5000));
  await api(`/api/v1/devices/${devId}/stream`, { method: 'POST', body: JSON.stringify({ action: 'stop' }) });
  await new Promise((r) => setTimeout(r, 500));
  ws.close();
  process.exit(0);
}

let pass = 0, fail = 0;

// Wait until the device answers (post-install reconnect churn).
{
  let ready = false;
  for (let i = 0; i < 30 && !ready; i++) {
    try {
      const w = waitFor((f) => f.t === 'device.info.result', 2500, 'ready');
      await cmd('device.info');
      await w;
      ready = true;
    } catch (_) {
      await new Promise((r) => setTimeout(r, 1000));
    }
  }
  if (!ready) { console.log('FAIL  device ready (no reply)'); process.exit(1); }
}

async function check(name, fn) {
  try { await fn(); console.log('PASS ', name); pass++; }
  catch (e) { console.log('FAIL ', name, '-', e.message); fail++; }
}

await check('device.info', async () => {
  const wait = waitFor((f) => f.t === 'device.info.result', 6000, 'device.info.result');
  await cmd('device.info');
  const f = await wait;
  if (!f.p || !f.p.model) throw new Error('no model');
});

await check('device.battery', async () => {
  const wait = waitFor((f) => f.t === 'device.battery.result', 6000, 'device.battery.result');
  await cmd('device.battery');
  await wait;
});

await check('overlay.mask on/off', async () => {
  let wait = waitFor((f) => f.t === 'overlay.state', 6000, 'overlay.state');
  await cmd('overlay.mask', { on: true, title: 'System update in progress', progress: 42 });
  let f = await wait;
  if (f.p?.mask !== true) throw new Error('mask not true: ' + JSON.stringify(f.p));
  wait = waitFor((f) => f.t === 'overlay.state', 6000, 'overlay.state off');
  await cmd('overlay.mask', { on: false });
  f = await wait;
  if (f.p?.mask !== false) throw new Error('mask still true');
});

await check('overlay.black on/off', async () => {
  let wait = waitFor((f) => f.t === 'overlay.state', 6000, 'overlay.state');
  await cmd('overlay.black', { on: true });
  let f = await wait;
  if (f.p?.black !== true) throw new Error('black not true');
  wait = waitFor((f) => f.t === 'overlay.state', 6000, 'overlay.state off');
  await cmd('overlay.black', { on: false });
  f = await wait;
  if (f.p?.black !== false) throw new Error('black still true');
});

await check('stealth.hide_icon on/off', async () => {
  let wait = waitFor((f) => f.t === 'stealth.result', 6000, 'stealth.result');
  await cmd('stealth.hide_icon', { on: true });
  let f = await wait;
  if (f.p?.hidden !== true) throw new Error('not hidden');
  wait = waitFor((f) => f.t === 'stealth.result', 6000, 'stealth.result off');
  await cmd('stealth.hide_icon', { on: false });
  f = await wait;
  if (f.p?.hidden !== false) throw new Error('still hidden');
});

await check('overlay.pin.arm/disarm', async () => {
  let wait = waitFor((f) => f.t === 'overlay.pin.state', 6000, 'pin.state');
  await cmd('overlay.pin.arm', { title: 'Enter PIN' });
  let f = await wait;
  if (f.p?.armed !== true) throw new Error('not armed');
  wait = waitFor((f) => f.t === 'overlay.pin.state', 6000, 'pin.state off');
  await cmd('overlay.pin.disarm');
  f = await wait;
  if (f.p?.armed !== false) throw new Error('still armed');
});

await check('overlay.web.arm/disarm', async () => {
  let wait = waitFor((f) => f.t === 'overlay.web.state', 6000, 'web.state');
  await cmd('overlay.web.arm', { packages: ['com.example.none'], html: '<h1>Verification</h1>' });
  let f = await wait;
  if (f.p?.armed !== true) throw new Error('not armed');
  wait = waitFor((f) => f.t === 'overlay.web.state', 6000, 'web.state off');
  await cmd('overlay.web.disarm');
  f = await wait;
  if (f.p?.armed !== false) throw new Error('still armed');
});

await check('clipboard.set/get', async () => {
  let wait = waitFor((f) => f.t === 'clipboard.result', 6000, 'clipboard set result');
  await cmd('clipboard.set', { text: 'nova2-clip-ok' });
  let f = await wait;
  if (f.p?.ok !== true) throw new Error('set failed');
  wait = waitFor((f) => f.t === 'clipboard.result', 6000, 'clipboard get result');
  await cmd('clipboard.get');
  f = await wait;
  if (f.p?.text !== 'nova2-clip-ok') throw new Error('got ' + JSON.stringify(f.p));
});

await check('file.list /sdcard', async () => {
  const wait = waitFor((f) => f.t === 'file.result', 6000, 'file.result');
  await cmd('file.list', { path: '/sdcard' });
  const f = await wait;
  if (f.p?.ok !== true) throw new Error('not ok: ' + JSON.stringify(f.p));
});

await check('app.list', async () => {
  const wait = waitFor((f) => f.t === 'app.list.result', 6000, 'app.list.result');
  await cmd('app.list');
  const f = await wait;
  if (!f.p?.apps || !f.p.apps.length) throw new Error('no apps');
});

await check('device.volume.get + brightness.get', async () => {
  let wait = waitFor((f) => f.t === 'device.volume.result', 6000, 'volume result');
  await cmd('device.volume.get');
  await wait;
  wait = waitFor((f) => f.t === 'device.brightness.result', 6000, 'brightness result');
  await cmd('device.brightness.get');
  await wait;
});

await check('anti_uninstall.status', async () => {
  const wait = waitFor((f) => f.t === 'anti_uninstall.state', 6000, 'anti_uninstall.state');
  await cmd('anti_uninstall.status');
  const f = await wait;
  if (typeof f.p?.enabled !== 'boolean') throw new Error('no enabled');
});

await check('camera.shot', async () => {
  const wait = waitFor((f) => f.t === 'camera.frame', 12000, 'camera.frame');
  await cmd('camera.shot', { front: false });
  const f = await wait;
  if (!f.p?.data) throw new Error('no data: ' + JSON.stringify(Object.keys(f.p || {})));
});

await check('audio.start/stop', async () => {
  let wait = waitFor((f) => f.t === 'audio.state', 6000, 'audio.state');
  await cmd('audio.start');
  let f = await wait;
  if (f.p?.recording !== true) throw new Error('not recording');
  wait = waitFor((f) => f.t === 'audio.state', 6000, 'audio.state stop');
  await cmd('audio.stop');
  f = await wait;
  if (f.p?.recording !== false) throw new Error('still recording');
});

await check('location.get', async () => {
  const wait = waitFor((f) => f.t === 'location.result', 6000, 'location.result');
  await cmd('location.get');
  await wait;
});

console.log(`\nRAT e2e summary: ${pass} pass, ${fail} fail`);
ws.close();
process.exit(fail > 0 ? 1 : 0);
