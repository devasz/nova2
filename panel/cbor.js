// Minimal CBOR codec (RFC 8949 subset) for nova2 Envelope §1.
// Supports: uint, negint, text, bstr, arrays, maps, floats (16/32/64), null, true, false.
// Does NOT support tags/indefinite lengths — not used by the protocol.

function readMajor(b, i) {
  if (i >= b.length) throw new Error('cbor: truncated');
  const ib = b[i];
  return { major: ib >> 5, info: ib & 0x1f };
}

function readArg(b, i, info) {
  if (info < 24) return [info, i];
  const n = { 24: 1, 25: 2, 26: 4, 27: 8 }[info];
  if (!n) throw new Error('cbor: unsupported additional info ' + info);
  if (i + n > b.length) throw new Error('cbor: truncated');
  let v = 0n;
  for (let k = 0; k < n; k++) v = (v << 8n) | BigInt(b[i + k]);
  if (n < 8) return [Number(v), i + n];
  return [v, i + n];
}

/** Decode one CBOR value from bytes (Uint8Array). Throws on trailing bytes. */
export function decodeCbor(bytes) {
  const [v, end] = dec(bytes, 0);
  if (end !== bytes.length) throw new Error('cbor: trailing bytes');
  return v;
}

function dec(b, i) {
  const { major, info } = readMajor(b, i);
  i++;
  if (info === 31) throw new Error('cbor: indefinite lengths unsupported');
  if (major === 0) { const [v, ni] = readArg(b, i, info); return [v, ni]; }
  if (major === 1) { const [v, ni] = readArg(b, i, info);
    return [typeof v === 'bigint' ? -1n - v : -1 - v, ni]; }
  if (major === 2 || major === 3) {
    const [len, ni] = readArg(b, i, info);
    if (ni + len > b.length) throw new Error('cbor: truncated');
    const raw = b.subarray(ni, ni + len);
    if (major === 2) return [new Uint8Array(raw), ni + len];
    return [new TextDecoder().decode(raw), ni + len];
  }
  if (major === 4) {
    const [len, ni] = readArg(b, i, info);
    const arr = [];
    let p = ni;
    for (let k = 0; k < len; k++) { const [v, np] = dec(b, p); arr.push(v); p = np; }
    return [arr, p];
  }
  if (major === 5) {
    const [len, ni] = readArg(b, i, info);
    const m = {};
    let p = ni;
    for (let k = 0; k < len; k++) {
      const [key, np] = dec(b, p);
      const [val, np2] = dec(b, np);
      m[typeof key === 'string' ? key : JSON.stringify(key)] = val;
      p = np2;
    }
    return [m, p];
  }
  if (major === 7) {
    if (info === 20) return [false, i];
    if (info === 21) return [true, i];
    if (info === 22) return [null, i];
    if (info === 23) return [undefined, i];
    if (info === 25) {
      if (i + 2 > b.length) throw new Error('cbor: truncated');
      const h = (b[i] << 8) | b[i + 1];
      const s = h >> 15, e = (h >> 10) & 0x1f, f = h & 0x3ff;
      let v;
      if (e === 0) v = Math.pow(2, -14) * (f / 1024);
      else if (e === 31) v = f ? NaN : (s ? -Infinity : Infinity);
      else v = Math.pow(2, e - 15) * (1 + f / 1024);
      return [s ? -v : v, i + 2];
    }
    if (info === 26) {
      if (i + 4 > b.length) throw new Error('cbor: truncated');
      const v = new DataView(b.buffer, b.byteOffset + i, 4).getFloat32(0);
      return [v, i + 4];
    }
    if (info === 27) {
      if (i + 8 > b.length) throw new Error('cbor: truncated');
      const v = new DataView(b.buffer, b.byteOffset + i, 8).getFloat64(0);
      return [v, i + 8];
    }
    throw new Error('cbor: unsupported simple value ' + info);
  }
  throw new Error('cbor: major ' + major);
}

/** Encode a JS value (null/bool/number/bigint/string/Uint8Array/Array/plain object) to CBOR. */
export function encodeCbor(value) {
  const out = [];
  enc(value, out);
  return new Uint8Array(out.flat(Infinity));
}

function enc(v, o) {
  if (v === null || v === undefined) { o.push(0xf6); return; }
  if (v === true) { o.push(0xf5); return; }
  if (v === false) { o.push(0xf4); return; }
  if (typeof v === 'bigint') {
    if (v >= 0n) { head(0, v, o); return; }
    head(1, -1n - v, o); return;
  }
  if (typeof v === 'number') {
    if (Number.isInteger(v) && Math.abs(v) <= Number.MAX_SAFE_INTEGER) {
      if (v >= 0) head(0, v, o); else head(1, -1 - v, o);
      return;
    }
    o.push(0xfb);
    const b = new Uint8Array(8);
    new DataView(b.buffer).setFloat64(0, v);
    o.push(Array.from(b));
    return;
  }
  if (typeof v === 'string') {
    const b = new TextEncoder().encode(v);
    head(3, b.length, o); o.push(Array.from(b));
    return;
  }
  if (v instanceof Uint8Array) { head(2, v.length, o); o.push(Array.from(v)); return; }
  if (Array.isArray(v)) {
    head(4, v.length, o);
    for (const item of v) enc(item, o);
    return;
  }
  if (typeof v === 'object') {
    const keys = Object.keys(v);
    head(5, keys.length, o);
    for (const k of keys) { enc(k, o); enc(v[k], o); }
    return;
  }
  throw new Error('cbor: unsupported type ' + typeof v);
}

function head(major, n, o) {
  const m = major << 5;
  if (n < 24) { o.push(m | n); return; }
  if (n < 256) { o.push(m | 24, n); return; }
  if (n < 65536) { o.push(m | 25, (n >> 8) & 0xff, n & 0xff); return; }
  if (n <= 4294967295) {
    o.push(m | 26, (n >>> 24) & 0xff, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff);
    return;
  }
  o.push(m | 27);
  let b = BigInt(n);
  const bytes = [];
  for (let k = 0; k < 8; k++) { bytes.unshift(Number(b & 0xffn)); b >>= 8n; }
  o.push(bytes);
}
