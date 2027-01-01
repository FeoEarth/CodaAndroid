// SPDX-License-Identifier: AGPL-3.0-or-later
// Zero-dependency pure-JS SHA-256, HMAC-SHA256, and AES-256-GCM (NIST SP 800-38D)
// interoperable with Kotlin TvConnectCrypto over plain LAN HTTP (where WebCrypto subtle is unavailable).
(function (global) {
  "use strict";

  const te = new TextEncoder();
  const td = new TextDecoder();

  function b64uEncode(bytes) {
    const chunks = [];
    const step = 0x4000;
    for (let i = 0; i < bytes.length; i += step) {
      chunks.push(String.fromCharCode.apply(null, bytes.subarray(i, i + step)));
    }
    return btoa(chunks.join("")).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  }

  function b64uDecode(str) {
    const clean = String(str || "").trim().replace(/-/g, "+").replace(/_/g, "/");
    const pad = clean.length % 4 === 0 ? "" : "=".repeat(4 - (clean.length % 4));
    const bin = atob(clean + pad);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function randomBytes(len) {
    if (!global.crypto || typeof global.crypto.getRandomValues !== "function") {
      throw new Error("Secure random generator unavailable");
    }
    const out = new Uint8Array(len);
    global.crypto.getRandomValues(out);
    return out;
  }

  // ---- SHA-256 ----
  const SHA_K = new Uint32Array([
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
  ]);

  function rotr(x, n) { return (x >>> n) | (x << (32 - n)); }

  function sha256(data) {
    const msg = data instanceof Uint8Array ? data : te.encode(String(data));
    const bitLen = msg.length * 8;
    const paddedLen = (((msg.length + 9 + 63) >> 6) << 6);
    const buf = new Uint8Array(paddedLen);
    buf.set(msg);
    buf[msg.length] = 0x80;
    const dv = new DataView(buf.buffer);
    dv.setUint32(paddedLen - 8, Math.floor(bitLen / 0x100000000), false);
    dv.setUint32(paddedLen - 4, bitLen >>> 0, false);

    let h0 = 0x6a09e667, h1 = 0xbb67ae85, h2 = 0x3c6ef372, h3 = 0xa54ff53a;
    let h4 = 0x510e527f, h5 = 0x9b05688c, h6 = 0x1f83d9ab, h7 = 0x5be0cd19;
    const w = new Uint32Array(64);

    for (let off = 0; off < paddedLen; off += 64) {
      for (let i = 0; i < 16; i++) w[i] = dv.getUint32(off + i * 4, false);
      for (let i = 16; i < 64; i++) {
        const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
        const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
      }
      let a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
      for (let i = 0; i < 64; i++) {
        const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        const ch = (e & f) ^ (~e & g);
        const temp1 = (h + S1 + ch + SHA_K[i] + w[i]) >>> 0;
        const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        const maj = (a & b) ^ (a & c) ^ (b & c);
        const temp2 = (S0 + maj) >>> 0;
        h = g; g = f; f = e; e = (d + temp1) >>> 0;
        d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
      }
      h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
      h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
    }
    const out = new Uint8Array(32);
    const odv = new DataView(out.buffer);
    odv.setUint32(0, h0, false); odv.setUint32(4, h1, false); odv.setUint32(8, h2, false); odv.setUint32(12, h3, false);
    odv.setUint32(16, h4, false); odv.setUint32(20, h5, false); odv.setUint32(24, h6, false); odv.setUint32(28, h7, false);
    return out;
  }

  function hmacSha256(keyBytes, dataBytes) {
    let k = keyBytes.length > 64 ? sha256(keyBytes) : keyBytes;
    const ipad = new Uint8Array(64 + dataBytes.length);
    const opad = new Uint8Array(96);
    for (let i = 0; i < 64; i++) {
      const kb = i < k.length ? k[i] : 0;
      ipad[i] = kb ^ 0x36;
      opad[i] = kb ^ 0x5c;
    }
    ipad.set(dataBytes, 64);
    opad.set(sha256(ipad), 64);
    return sha256(opad);
  }

  function signRequest(secretB64, method, path, tsSec) {
    const key = b64uDecode(secretB64);
    const msg = te.encode(method.toUpperCase() + "\n" + path + "\n" + tsSec);
    return b64uEncode(hmacSha256(key, msg));
  }

  // ---- AES-256 (FIPS-197) ----
  const SBOX = new Uint8Array([
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
  ]);
  const RCON = [0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];

  function xtime(a) { return ((a << 1) ^ ((a & 0x80) ? 0x1b : 0)) & 0xff; }

  function expandAes256Key(key) {
    if (key.length !== 32) throw new Error("Expected 32-byte AES-256 key");
    const rk = new Uint8Array(240);
    rk.set(key);
    let bytes = 32;
    let rconIdx = 1;
    const temp = new Uint8Array(4);
    while (bytes < 240) {
      temp[0] = rk[bytes - 4]; temp[1] = rk[bytes - 3]; temp[2] = rk[bytes - 2]; temp[3] = rk[bytes - 1];
      if (bytes % 32 === 0) {
        const t = temp[0];
        temp[0] = SBOX[temp[1]] ^ RCON[rconIdx++];
        temp[1] = SBOX[temp[2]];
        temp[2] = SBOX[temp[3]];
        temp[3] = SBOX[t];
      } else if (bytes % 32 === 16) {
        temp[0] = SBOX[temp[0]]; temp[1] = SBOX[temp[1]]; temp[2] = SBOX[temp[2]]; temp[3] = SBOX[temp[3]];
      }
      for (let i = 0; i < 4; i++) {
        rk[bytes] = rk[bytes - 32] ^ temp[i];
        bytes++;
      }
    }
    return rk;
  }

  function aes256EncryptBlock(rk, input) {
    const s = new Uint8Array(16);
    for (let i = 0; i < 16; i++) s[i] = input[i] ^ rk[i];
    for (let r = 1; r <= 14; r++) {
      for (let i = 0; i < 16; i++) s[i] = SBOX[s[i]];
      let t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t;
      t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
      t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t;
      if (r < 14) {
        for (let c = 0; c < 4; c++) {
          const i = c * 4;
          const a0 = s[i], a1 = s[i + 1], a2 = s[i + 2], a3 = s[i + 3];
          const u = a0 ^ a1 ^ a2 ^ a3;
          s[i] ^= u ^ xtime(a0 ^ a1);
          s[i + 1] ^= u ^ xtime(a1 ^ a2);
          s[i + 2] ^= u ^ xtime(a2 ^ a3);
          s[i + 3] ^= u ^ xtime(a3 ^ a0);
        }
      }
      const ro = r * 16;
      for (let i = 0; i < 16; i++) s[i] ^= rk[ro + i];
    }
    return s;
  }

  // ---- GHASH & AES-256-GCM (4-bit Shoup table) ----
  const GHASH_R = new Uint16Array(16);
  for (let i = 0; i < 16; i++) {
    let r = 0;
    if (i & 1) r ^= 0x1c20;
    if (i & 2) r ^= 0x3840;
    if (i & 4) r ^= 0x7080;
    if (i & 8) r ^= 0xe100;
    GHASH_R[i] = r;
  }

  function buildGhashTable(H) {
    const m = new Uint32Array(16 * 4);
    const dv = new DataView(H.buffer, H.byteOffset, 16);
    m[8 * 4] = dv.getUint32(0, false);
    m[8 * 4 + 1] = dv.getUint32(4, false);
    m[8 * 4 + 2] = dv.getUint32(8, false);
    m[8 * 4 + 3] = dv.getUint32(12, false);
    for (let bit = 4; bit >= 1; bit >>= 1) {
      const prev = (bit << 1) * 4;
      const cur = bit * 4;
      const p0 = m[prev], p1 = m[prev + 1], p2 = m[prev + 2], p3 = m[prev + 3];
      const lsb = p3 & 1;
      m[cur] = (p0 >>> 1) ^ (lsb ? 0xe1000000 : 0);
      m[cur + 1] = (p1 >>> 1) | ((p0 & 1) << 31);
      m[cur + 2] = (p2 >>> 1) | ((p1 & 1) << 31);
      m[cur + 3] = (p3 >>> 1) | ((p2 & 1) << 31);
    }
    for (let i = 2; i < 16; i <<= 1) {
      for (let j = 1; j < i; j++) {
        const dst = (i + j) * 4, a = i * 4, b = j * 4;
        m[dst] = m[a] ^ m[b];
        m[dst + 1] = m[a + 1] ^ m[b + 1];
        m[dst + 2] = m[a + 2] ^ m[b + 2];
        m[dst + 3] = m[a + 3] ^ m[b + 3];
      }
    }
    return m;
  }

  function ghashMul(y, table) {
    let z0 = 0, z1 = 0, z2 = 0, z3 = 0;
    for (let i = 15; i >= 0; i--) {
      const byte = y[i];
      for (let shift = 0; shift <= 4; shift += 4) {
        const nib = (byte >>> shift) & 0xf;
        const r = GHASH_R[z3 & 0xf];
        z3 = (z3 >>> 4) | (z2 << 28);
        z2 = (z2 >>> 4) | (z1 << 28);
        z1 = (z1 >>> 4) | (z0 << 28);
        z0 = (z0 >>> 4) ^ (r << 16);
        const off = nib * 4;
        z0 ^= table[off];
        z1 ^= table[off + 1];
        z2 ^= table[off + 2];
        z3 ^= table[off + 3];
      }
    }
    y[0] = z0 >>> 24; y[1] = (z0 >>> 16) & 0xff; y[2] = (z0 >>> 8) & 0xff; y[3] = z0 & 0xff;
    y[4] = z1 >>> 24; y[5] = (z1 >>> 16) & 0xff; y[6] = (z1 >>> 8) & 0xff; y[7] = z1 & 0xff;
    y[8] = z2 >>> 24; y[9] = (z2 >>> 16) & 0xff; y[10] = (z2 >>> 8) & 0xff; y[11] = z2 & 0xff;
    y[12] = z3 >>> 24; y[13] = (z3 >>> 16) & 0xff; y[14] = (z3 >>> 8) & 0xff; y[15] = z3 & 0xff;
  }

  function ghash(H, aad, ct) {
    const table = buildGhashTable(H);
    const y = new Uint8Array(16);
    function feed(data) {
      const blocks = Math.ceil(data.length / 16);
      for (let b = 0; b < blocks; b++) {
        const off = b * 16;
        const lim = Math.min(16, data.length - off);
        for (let i = 0; i < lim; i++) y[i] ^= data[off + i];
        ghashMul(y, table);
      }
    }
    feed(aad);
    feed(ct);
    const lenBlock = new Uint8Array(16);
    const dv = new DataView(lenBlock.buffer);
    const aadBits = aad.length * 8;
    const ctBits = ct.length * 8;
    dv.setUint32(0, Math.floor(aadBits / 0x100000000), false);
    dv.setUint32(4, aadBits >>> 0, false);
    dv.setUint32(8, Math.floor(ctBits / 0x100000000), false);
    dv.setUint32(12, ctBits >>> 0, false);
    for (let i = 0; i < 16; i++) y[i] ^= lenBlock[i];
    ghashMul(y, table);
    return y;
  }

  function inc32(ctr) {
    const next = new Uint8Array(ctr);
    const dv = new DataView(next.buffer);
    dv.setUint32(12, (dv.getUint32(12, false) + 1) >>> 0, false);
    return next;
  }

  function gctr(rk, icb, data) {
    const out = new Uint8Array(data.length);
    let cb = new Uint8Array(icb);
    for (let off = 0; off < data.length; off += 16) {
      const ks = aes256EncryptBlock(rk, cb);
      const n = Math.min(16, data.length - off);
      for (let i = 0; i < n; i++) out[off + i] = data[off + i] ^ ks[i];
      cb = inc32(cb);
    }
    return out;
  }

  function encryptAesGcmText(secretB64, plaintext, aadStr) {
    const rk = expandAes256Key(b64uDecode(secretB64));
    const H = aes256EncryptBlock(rk, new Uint8Array(16));
    const iv = randomBytes(12);
    const j0 = new Uint8Array(16);
    j0.set(iv, 0);
    j0[15] = 1;
    const pt = te.encode(String(plaintext));
    const aad = te.encode(String(aadStr || ""));
    const ct = gctr(rk, inc32(j0), pt);
    const s = ghash(H, aad, ct);
    const tag = gctr(rk, j0, s);
    const combined = new Uint8Array(ct.length + 16);
    combined.set(ct, 0);
    combined.set(tag, ct.length);
    return { iv: b64uEncode(iv), ct: b64uEncode(combined) };
  }

  function decryptAesGcmText(secretB64, ivB64, ctB64, aadStr) {
    const rk = expandAes256Key(b64uDecode(secretB64));
    const H = aes256EncryptBlock(rk, new Uint8Array(16));
    const iv = b64uDecode(ivB64);
    if (iv.length !== 12) throw new Error("Invalid IV");
    const combined = b64uDecode(ctB64);
    if (combined.length < 16) throw new Error("Invalid ciphertext");
    const ct = combined.subarray(0, combined.length - 16);
    const tag = combined.subarray(combined.length - 16);
    const j0 = new Uint8Array(16);
    j0.set(iv, 0);
    j0[15] = 1;
    const aad = te.encode(String(aadStr || ""));
    const expectedTag = gctr(rk, j0, ghash(H, aad, ct));
    let diff = 0;
    for (let i = 0; i < 16; i++) diff |= (tag[i] ^ expectedTag[i]);
    if (diff !== 0) throw new Error("GCM auth tag mismatch");
    const pt = gctr(rk, inc32(j0), ct);
    return td.decode(pt);
  }

  const api = {
    b64uEncode,
    b64uDecode,
    sha256,
    hmacSha256,
    signRequest,
    encryptAesGcmText,
    decryptAesGcmText,
  };
  global.CodaCrypto = api;
  if (typeof module !== "undefined" && module.exports) module.exports = api;
})(typeof window !== "undefined" ? window : globalThis);
