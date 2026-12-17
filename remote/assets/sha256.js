// Bounded streaming SHA-256 (FIPS 180-4) for browser-side media hashing.
// No dependencies, no WebCrypto whole-buffer requirement and no storage.
// Callers feed bounded slices (for example <= 1 MiB) and can cancel between
// slices. Verified offline against Node's crypto reference and known vectors.

const K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

const INITIAL_STATE = new Uint32Array([
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
  0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
]);

const HEX = '0123456789abcdef';

function toBytes(input) {
  if (input instanceof Uint8Array) return input;
  if (input instanceof ArrayBuffer) return new Uint8Array(input);
  if (ArrayBuffer.isView(input)) {
    return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
  }
  throw new TypeError('sha256 input must be bytes');
}

export class Sha256 {
  constructor() {
    this.h = new Uint32Array(INITIAL_STATE);
    this.w = new Uint32Array(64);
    this.buffer = new Uint8Array(64);
    this.bufferLength = 0;
    this.bytes = 0;
  }

  update(input) {
    const data = toBytes(input);
    const len = data.length;
    if (len === 0) return this;
    this.bytes += len;
    let pos = 0;
    if (this.bufferLength > 0) {
      const take = Math.min(64 - this.bufferLength, len);
      this.buffer.set(data.subarray(0, take), this.bufferLength);
      this.bufferLength += take;
      pos += take;
      if (this.bufferLength === 64) {
        this._compress(this.buffer, 0);
        this.bufferLength = 0;
      }
    }
    while (pos + 64 <= len) {
      this._compress(data, pos);
      pos += 64;
    }
    if (pos < len) {
      this.buffer.set(data.subarray(pos), 0);
      this.bufferLength = len - pos;
    }
    return this;
  }

  _compress(data, offset) {
    const w = this.w;
    for (let i = 0; i < 16; i += 1) {
      const j = offset + (i << 2);
      w[i] = ((data[j] << 24) | (data[j + 1] << 16) | (data[j + 2] << 8) | data[j + 3]) >>> 0;
    }
    for (let i = 16; i < 64; i += 1) {
      const x = w[i - 15];
      const y = w[i - 2];
      const s0 = ((x >>> 7) | (x << 25)) ^ ((x >>> 18) | (x << 14)) ^ (x >>> 3);
      const s1 = ((y >>> 17) | (y << 15)) ^ ((y >>> 19) | (y << 13)) ^ (y >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }
    const h = this.h;
    let a = h[0];
    let b = h[1];
    let c = h[2];
    let d = h[3];
    let e = h[4];
    let f = h[5];
    let g = h[6];
    let k = h[7];
    for (let i = 0; i < 64; i += 1) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ (~e & g);
      const temp1 = (k + S1 + ch + K[i] + w[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;
      k = g;
      g = f;
      f = e;
      e = (d + temp1) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (temp1 + temp2) >>> 0;
    }
    h[0] = (h[0] + a) >>> 0;
    h[1] = (h[1] + b) >>> 0;
    h[2] = (h[2] + c) >>> 0;
    h[3] = (h[3] + d) >>> 0;
    h[4] = (h[4] + e) >>> 0;
    h[5] = (h[5] + f) >>> 0;
    h[6] = (h[6] + g) >>> 0;
    h[7] = (h[7] + k) >>> 0;
  }

  digestHex() {
    const remainder = this.buffer.subarray(0, this.bufferLength);
    const padLength = this.bufferLength < 56 ? 64 : 128;
    const padding = new Uint8Array(padLength);
    padding.set(remainder, 0);
    padding[this.bufferLength] = 0x80;
    const bitLength = this.bytes * 8;
    const high = Math.floor(bitLength / 0x100000000) >>> 0;
    const low = (bitLength % 0x100000000) >>> 0;
    const view = new DataView(padding.buffer);
    view.setUint32(padLength - 8, high, false);
    view.setUint32(padLength - 4, low, false);
    const saved = new Uint32Array(this.h);
    this._compress(padding, 0);
    if (padLength === 128) this._compress(padding, 64);
    let hex = '';
    for (let i = 0; i < 8; i += 1) {
      const word = this.h[i];
      hex += HEX[(word >>> 28) & 0xf] + HEX[(word >>> 24) & 0xf]
        + HEX[(word >>> 20) & 0xf] + HEX[(word >>> 16) & 0xf]
        + HEX[(word >>> 12) & 0xf] + HEX[(word >>> 8) & 0xf]
        + HEX[(word >>> 4) & 0xf] + HEX[word & 0xf];
    }
    this.h.set(saved);
    return hex;
  }
}

export function sha256StreamHex(parts) {
  const hasher = new Sha256();
  for (const part of parts) hasher.update(part);
  return hasher.digestHex();
}
