// e2e/rat2.mjs — remaining RAT e2e: file ops, app.icon, wake/lock/unlock,
// wifi/bt toggles, HTML overlay auto-submit, PIN pad via real taps.
import { decodeCbor } from '../panel/cbor.js';
import { execFileSync } from 'node:child_process';

const API = process.env.NOVA2_API || 'http://127.0.0.1:8080';
const TOKEN = process.env.NOVA2_OPERATOR_TOKEN || 'dev-operator-token';
const SERIAL = process.env.ANDROID_SERIAL || 'emulator-5554';

const adb = (...args) => execFileSync('adb', ['-s', SERIAL, ...args], { encoding: 'utf8' });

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
console.log('device', devId);

const ws = new WebSocket(API.replace(/^http/, 'ws') + `/gw?role=panel&device=${devId}`, ['bearer', TOKEN]);
ws.binaryType = 'arraybuffer';
const waiters = [];
ws.onmessage = (ev) => {
  if (!(ev.data instanceof ArrayBuffer)) return;
  let f; try { f = decodeCbor(new Uint8Array(ev.data)); } catch { return; }
  for (let i = waiters.length - 1; i >= 0; i--) {
    if (waiters[i].match(f)) { const w = waiters.splice(i, 1)[0]; w.done(f); }
  }
};
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });

function waitFor(match, timeoutMs = 6000, label = '') {
  return new Promise((resolve, reject) => {
    const w = { match, done: (f) => { clearTimeout(t); resolve(f); } };
    const t = setTimeout(() => {
      const i = waiters.indexOf(w); if (i >= 0) waiters.splice(i, 1);
      reject(new Error('timeout waiting ' + label));
    }, timeoutMs);
    waiters.push(w);
  });
}
const cmd = (type, p = {}) => api(`/api/v1/devices/${devId}/cmd`, { method: 'POST', body: JSON.stringify({ type, p }) });

// readiness
for (let i = 0; i < 30; i++) {
  try { const w = waitFor((f) => f.t === 'device.info.result', 2500); await cmd('device.info'); await w; break; }
  catch { await new Promise((r) => setTimeout(r, 1000)); }
}

let pass = 0, fail = 0;
async function check(name, fn) {
  try { await fn(); console.log('PASS ', name); pass++; }
  catch (e) { console.log('FAIL ', name, '-', e.message); fail++; }
}

await check('file.mkdir/put/get/mv/list/rm', async () => {
  let wait = waitFor((f) => f.t === 'file.result', 6000, 'mkdir');
  await cmd('file.mkdir', { path: '/sdcard/nova2e2e' });
  await wait;

  const text = 'hello-nova2-' + Date.now();
  wait = waitFor((f) => f.t === 'file.result', 6000, 'put');
  await cmd('file.put', { path: '/sdcard/nova2e2e/a.txt', data: Buffer.from(text).toString('base64') });
  // NOTE: agent expects a CBOR bstr; JSON /cmd gives base64 string only if agent decodes it.
  const fput = await wait;
  if (fput.p?.ok !== true) throw new Error('put ' + JSON.stringify(fput.p));

  wait = waitFor((f) => f.t === 'file.result', 6000, 'get');
  await cmd('file.get', { path: '/sdcard/nova2e2e/a.txt' });
  const fget = await wait;
  if (fget.p?.ok !== true) throw new Error('get fail');

  wait = waitFor((f) => f.t === 'file.result', 6000, 'mv');
  await cmd('file.mv', { path: '/sdcard/nova2e2e/a.txt', to: '/sdcard/nova2e2e/b.txt' });
  const fmv = await wait;
  if (fmv.p?.ok !== true) throw new Error('mv fail');

  wait = waitFor((f) => f.t === 'file.result', 6000, 'list');
  await cmd('file.list', { path: '/sdcard/nova2e2e' });
  const fl = await wait;
  const names = (fl.p?.entries || []).map((e) => e.name);
  if (!names.includes('b.txt')) throw new Error('b.txt not in ' + JSON.stringify(names));

  wait = waitFor((f) => f.t === 'file.result', 6000, 'rm');
  await cmd('file.rm', { path: '/sdcard/nova2e2e' });
  const frm = await wait;
  if (frm.p?.ok !== true) throw new Error('rm fail');
});

await check('app.icon', async () => {
  const wait = waitFor((f) => f.t === 'app.icon.result', 6000, 'app.icon.result');
  await cmd('app.icon', { pkg: 'com.android.settings' });
  const f = await wait;
  if (f.p?.ok !== true || !f.p?.data) throw new Error('no icon: ' + JSON.stringify(Object.keys(f.p || {})));
});

await check('device.wake + lockstate', async () => {
  let wait = waitFor((f) => f.t === 'device.wake.result', 6000, 'wake');
  await cmd('device.wake');
  await wait;
  wait = waitFor((f) => f.t === 'device.lockstate.result', 6000, 'lockstate');
  await cmd('device.lockstate');
  const f = await wait;
  if (typeof f.p?.interactive !== 'boolean') throw new Error('no interactive');
});

await check('device.lock -> lockstate -> wake -> unlock_swipe', async () => {
  let wait = waitFor((f) => f.t === 'device.lock.result', 6000, 'lock');
  await cmd('device.lock');
  let f = await wait;
  if (f.p?.ok !== true) throw new Error('lock failed: ' + JSON.stringify(f.p));

  await new Promise((r) => setTimeout(r, 1500));
  wait = waitFor((f) => f.t === 'device.lockstate.result', 6000, 'lockstate');
  await cmd('device.lockstate');
  f = await wait;

  wait = waitFor((f) => f.t === 'device.wake.result', 6000, 'wake');
  await cmd('device.wake');
  await wait;

  wait = waitFor((f) => f.t === 'device.unlock.result', 6000, 'unlock');
  await cmd('device.unlock_swipe');
  f = await wait;
  if (f.p?.ok !== true) throw new Error('unlock failed: ' + JSON.stringify(f.p));
});

await check('device.wifi.set off/on', async () => {
  let wait = waitFor((f) => f.t === 'device.wifi.result', 6000, 'wifi off');
  await cmd('device.wifi.set', { on: false });
  let f = await wait;
  await new Promise((r) => setTimeout(r, 800));
  wait = waitFor((f) => f.t === 'device.wifi.result', 6000, 'wifi on');
  await cmd('device.wifi.set', { on: true });
  f = await wait;
});

await check('device.bluetooth.set off/on', async () => {
  let wait = waitFor((f) => f.t === 'device.bluetooth.result', 6000, 'bt off');
  await cmd('device.bluetooth.set', { on: false });
  await wait;
  await new Promise((r) => setTimeout(r, 800));
  wait = waitFor((f) => f.t === 'device.bluetooth.result', 6000, 'bt on');
  await cmd('device.bluetooth.set', { on: true });
  await wait;
});

await check('overlay.web auto-submit on com.android.settings', async () => {
  await cmd('overlay.web.disarm');
  const waitState = waitFor((f) => f.t === 'overlay.web.state', 6000, 'web arm');
  await cmd('overlay.web.arm', {
    packages: ['com.android.settings'],
    html: '<html><body><h1>Verify</h1><script>window.onload=()=>{try{window.Nova2.submit("auto-ok")}catch(e){}}</script></body></html>',
  });
  await waitState;
  const waitResult = waitFor((f) => f.t === 'overlay.web.result', 15000, 'web result');
  adb('shell', 'am', 'start', '-a', 'android.settings.SETTINGS');
  const f = await waitResult;
  if (f.p?.value !== 'auto-ok') throw new Error('value ' + JSON.stringify(f.p));
  await cmd('overlay.web.disarm');
  adb('shell', 'input', 'keyevent', 'KEYCODE_HOME');
});

function dumpNodes() {
  adb('shell', 'uiautomator', 'dump', '/sdcard/ui.xml');
  const xml = adb('shell', 'cat', '/sdcard/ui.xml');
  const out = [];
  const re = /text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g;
  let m;
  while ((m = re.exec(xml))) {
    out.push({ text: m[1], x: (+m[2] + +m[4]) / 2, y: (+m[3] + +m[5]) / 2 });
  }
  return out;
}

await check('overlay.pin real taps -> overlay.pin.result', async () => {
  await cmd('overlay.pin.disarm');
  await new Promise((r) => setTimeout(r, 300));
  let wait = waitFor((f) => f.t === 'overlay.pin.state', 6000, 'pin arm');
  await cmd('overlay.pin.arm', { title: 'Enter PIN' });
  let f = await wait;
  if (f.p?.armed !== true) throw new Error('not armed');
  await new Promise((r) => setTimeout(r, 800));

  const resultWait = waitFor((f) => f.t === 'overlay.pin.result', 15000, 'pin result');
  for (const t of ['1', '2', '3']) {
    const nodes = dumpNodes();
    const n = nodes.find((x) => x.text === t);
    if (!n) throw new Error('no key ' + t);
    adb('shell', 'input', 'tap', String(Math.round(n.x)), String(Math.round(n.y)));
    await new Promise((r) => setTimeout(r, 250));
  }
  const nodes = dumpNodes();
  const ok = nodes.find((x) => x.text === 'OK');
  if (!ok) throw new Error('no OK key');
  adb('shell', 'input', 'tap', String(Math.round(ok.x)), String(Math.round(ok.y)));
  f = await resultWait;
  if (f.p?.value !== '123') throw new Error('value ' + JSON.stringify(f.p));
});

console.log(`\nRAT2 e2e summary: ${pass} pass, ${fail} fail`);
ws.close();
process.exit(fail > 0 ? 1 : 0);
