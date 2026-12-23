import test from 'node:test';
import assert from 'node:assert/strict';
import { decodeCbor, encodeCbor } from '../cbor.js';
import { scalePoint } from '../screenview.js';

const roundtrip = (v) => decodeCbor(encodeCbor(v));

test('round-trip: map with string keys, uint, int64, text, bstr, nested arrays, floats, null', () => {
  const v = {
    v: 2, t: 'input.cmd', seq: 42, ts: 1700000000000n,
    text: 'héllo ☕', bin: new Uint8Array([0, 1, 255, 128]),
    nested: [1, [2, [3, -4]]], f: 3.14159, g: -0.5,
    n: null, ok: true, off: false, neg: -7, bignum: 9007199254740993n,
  };
  const out = roundtrip(v);
  assert.equal(out.v, 2);
  assert.equal(out.seq, 42);
  assert.equal(out.ts, 1700000000000n);
  assert.equal(out.text, 'héllo ☕');
  assert.deepEqual(Array.from(out.bin), [0, 1, 255, 128]);
  assert.deepEqual(out.nested, [1, [2, [3, -4]]]);
  assert.equal(out.f, 3.14159);
  assert.equal(out.g, -0.5);
  assert.equal(out.n, null);
  assert.equal(out.ok, true);
  assert.equal(out.off, false);
  assert.equal(out.neg, -7);
  assert.equal(out.bignum, 9007199254740993n);
});

test('decodeCbor: known RFC vectors', () => {
  assert.equal(decodeCbor(new Uint8Array([0])), 0);
  assert.equal(decodeCbor(new Uint8Array([0x17])), 23);
  assert.equal(decodeCbor(new Uint8Array([0x18, 24])), 24);
  assert.equal(decodeCbor(new Uint8Array([0x19, 0x01, 0x00])), 256);
  assert.equal(decodeCbor(new Uint8Array([0x20])), -1);
  assert.equal(decodeCbor(new Uint8Array([0x29])), -10);
  assert.equal(decodeCbor(new Uint8Array([0xf4])), false);
  assert.equal(decodeCbor(new Uint8Array([0xf6])), null);
  assert.equal(decodeCbor(new Uint8Array([0x62, 0x61, 0x62])), 'ab');
  assert.deepEqual(decodeCbor(new Uint8Array([0x82, 0x01, 0x02])), [1, 2]);
  assert.equal(decodeCbor(new Uint8Array([0xf9, 0x7c, 0x00])), Infinity);
  assert.equal(decodeCbor(new Uint8Array([0xfa, 0x7f, 0x7f, 0xff, 0xff])), 3.4028234663852886e38);
});

test('encodeCbor: canonical sample', () => {
  assert.deepEqual(Array.from(encodeCbor(1)), [1]);
  assert.deepEqual(Array.from(encodeCbor(-1)), [0x20]);
  assert.deepEqual(Array.from(encodeCbor(1000)), [0x19, 0x03, 0xe8]);
  assert.deepEqual(Array.from(encodeCbor('a')), [0x61, 0x61]);
  assert.deepEqual(Array.from(encodeCbor([])), [0x80]);
  assert.deepEqual(Array.from(encodeCbor({})), [0xa0]);
});

test('truncated input throws', () => {
  assert.throws(() => decodeCbor(new Uint8Array([0x63, 0x61])));
  assert.throws(() => decodeCbor(new Uint8Array([])));
});

// --- coordinate scaling

function fakeCanvas(w, h) {
  return { getBoundingClientRect: () => ({ left: 10, top: 20, width: w, height: h }) };
}

test('scalePoint maps client coords to device pixels', () => {
  const c = fakeCanvas(100, 200); // device 1080x2400
  const p = scalePoint(10, 20, c, 1080, 2400);
  assert.deepEqual(p, { x: 0, y: 0 });
  assert.deepEqual(scalePoint(60, 120, c, 1080, 2400), { x: 540, y: 1200 });
  assert.deepEqual(scalePoint(110, 220, c, 1080, 2400), { x: 1079, y: 2399 }); // clamped
  assert.deepEqual(scalePoint(5, 10, c, 1080, 2400), { x: 0, y: 0 }); // clamped
  assert.deepEqual(scalePoint(35, 70, c, 1080, 2400), { x: 270, y: 600 }); // rounding
});

// --- envelope assembly

test('input.cmd envelope has all required fields and decodes back', () => {
  const seq = 5, ts = 1700000000000n;
  const bytes = encodeCbor({
    v: 2, t: 'input.cmd', seq, d: 'abc', ts,
    n: '0123456789abcdef', cg: 7, cid: 'cid-1',
    p: { kind: 'tap', x: 10, y: 20, displayId: 0 },
  });
  const e = decodeCbor(bytes);
  assert.equal(e.v, 2);
  assert.equal(e.t, 'input.cmd');
  assert.equal(e.seq, 5);
  assert.equal(e.d, 'abc');
  assert.equal(e.ts, 1700000000000n);
  assert.match(e.n, /^[0-9a-f]{16}$/);
  assert.equal(e.cg, 7);
  assert.equal(e.cid, 'cid-1');
  assert.equal(e.p.kind, 'tap');
  assert.equal(e.p.x, 10);
  // envelope is a CBOR map (major type 5), top byte 0xa_
  assert.ok((bytes[0] >> 5) === 5);
});

test('null p absent, not encoded', () => {
  const e = decodeCbor(encodeCbor({ v: 2, t: 'ping' }));
  assert.equal(e.p, undefined);
});
