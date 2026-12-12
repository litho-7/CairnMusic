"use strict";

function bytesToHex(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += (bytes[i] & 0xff).toString(16).padStart(2, "0");
  }
  return out;
}

function hexToBytes(hex) {
  const clean = String(hex || "").replace(/\s+/g, "");
  const out = new Uint8Array(Math.floor(clean.length / 2));
  for (let i = 0; i < out.length; i++) {
    out[i] = parseInt(clean.substr(i * 2, 2), 16) || 0;
  }
  return out;
}

class WordArray {
  constructor(words = [], sigBytes) {
    if (words instanceof Uint8Array) {
      const arr = [];
      for (let i = 0; i < words.length; i += 4) {
        const w =
          ((words[i] || 0) << 24) |
          ((words[i + 1] || 0) << 16) |
          ((words[i + 2] || 0) << 8) |
          (words[i + 3] || 0);
        arr.push(w | 0);
      }
      this.words = arr;
      this.sigBytes = sigBytes !== undefined ? sigBytes : words.length;
    } else {
      this.words = words.slice();
      this.sigBytes = sigBytes !== undefined ? sigBytes : words.length * 4;
    }
  }

  toBytes() {
    const out = new Uint8Array(this.sigBytes);
    for (let i = 0; i < this.sigBytes; i++) {
      const w = this.words[i >>> 2] || 0;
      out[i] = (w >>> (24 - (i % 4) * 8)) & 0xff;
    }
    return out;
  }

  toHex() {
    return bytesToHex(this.toBytes());
  }

  toString(encoder) {
    const enc = encoder || encHex;
    return enc.stringify(this);
  }

  concat(other) {
    const a = this.toBytes();
    const b = other.toBytes();
    const combined = new Uint8Array(a.length + b.length);
    combined.set(a, 0);
    combined.set(b, a.length);
    return new WordArray(combined, combined.length);
  }

  clone() {
    return new WordArray(this.words, this.sigBytes);
  }

  static random(nBytes) {
    const bytes = new Uint8Array(nBytes);
    for (let i = 0; i < nBytes; i++) {
      bytes[i] = Math.floor(Math.random() * 256);
    }
    return new WordArray(bytes, nBytes);
  }
}

const encHex = {
  stringify(wa) {
    return wa.toHex();
  },
  parse(hexStr) {
    const bytes = hexToBytes(hexStr);
    return new WordArray(bytes, bytes.length);
  }
};

const encUtf8 = {
  stringify(wa) {
    if (__bridge && typeof __bridge.hexToUtf8 === "function") {
      return __bridge.hexToUtf8(wa.toHex());
    }
    return Buffer.from(wa.toBytes()).toString("utf8");
  },
  parse(utf8Str) {
    if (__bridge && typeof __bridge.utf8ToHex === "function") {
      return encHex.parse(__bridge.utf8ToHex(String(utf8Str ?? "")));
    }
    const bytes = Buffer.from(String(utf8Str ?? ""), "utf8");
    return new WordArray(bytes, bytes.length);
  }
};

const encBase64 = {
  stringify(wa) {
    if (__bridge && typeof __bridge.base64EncodeHex === "function") {
      return __bridge.base64EncodeHex(wa.toHex());
    }
    return Buffer.from(wa.toBytes()).toString("base64");
  },
  parse(b64Str) {
    if (__bridge && typeof __bridge.base64DecodeToHex === "function") {
      return encHex.parse(__bridge.base64DecodeToHex(String(b64Str ?? "")));
    }
    const bytes = Buffer.from(String(b64Str ?? ""), "base64");
    return new WordArray(bytes, bytes.length);
  }
};

const encLatin1 = {
  stringify(wa) {
    const bytes = wa.toBytes();
    let s = "";
    for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return s;
  },
  parse(latin1Str) {
    const s = String(latin1Str ?? "");
    const bytes = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) bytes[i] = s.charCodeAt(i) & 0xff;
    return new WordArray(bytes, bytes.length);
  }
};

function toWordArray(input) {
  if (input instanceof WordArray) return input;
  if (input instanceof Uint8Array) return new WordArray(input, input.length);
  return encUtf8.parse(String(input ?? ""));
}

function makeHashFn(algo) {
  return function (message) {
    const wa = toWordArray(message);
    const hex = __bridge.hash(algo, wa.toHex());
    return encHex.parse(hex);
  };
}

function makeHmacFn(algo) {
  return function (message, key) {
    const msgWa = toWordArray(message);
    const keyWa = toWordArray(key);
    const hex = __bridge.hmac(algo, keyWa.toHex(), msgWa.toHex());
    return encHex.parse(hex);
  };
}

const modeCBC = { name: "CBC" };
const modeECB = { name: "ECB" };
const modeCTR = { name: "CTR" };
const padPkcs7 = { name: "PKCS5Padding" };
const padNoPadding = { name: "NoPadding" };
const padZeroPadding = { name: "ZeroPadding" };

class CipherParams {
  constructor(params) {
    this.ciphertext = params.ciphertext;
    this.key = params.key;
    this.iv = params.iv;
    this.salt = params.salt;
    this.mode = params.mode || modeCBC;
    this.padding = params.padding || padPkcs7;
  }

  toString(formatter) {
    if (formatter && typeof formatter.stringify === "function") {
      return formatter.stringify(this);
    }
    return OpenSSLFormatter.stringify(this);
  }
}

const OpenSSLFormatter = {
  stringify(cp) {
    let wordArray;
    if (cp.salt) {
      const saltedHeader = encUtf8.parse("Salted__");
      wordArray = saltedHeader.concat(cp.salt).concat(cp.ciphertext);
    } else {
      wordArray = cp.ciphertext;
    }
    return encBase64.stringify(wordArray);
  },
  parse(str) {
    const ct = encBase64.parse(str);
    const bytes = ct.toBytes();
    // Check "Salted__" (53 61 6c 74 65 64 5f 5f)
    if (
      bytes.length >= 16 &&
      bytes[0] === 0x53 && bytes[1] === 0x61 && bytes[2] === 0x6c && bytes[3] === 0x74 &&
      bytes[4] === 0x65 && bytes[5] === 0x64 && bytes[6] === 0x5f && bytes[7] === 0x5f
    ) {
      const salt = new WordArray(bytes.subarray(8, 16), 8);
      const ciphertext = new WordArray(bytes.subarray(16), bytes.length - 16);
      return new CipherParams({ ciphertext, salt });
    }
    return new CipherParams({ ciphertext: ct });
  }
};

function evpBytesToKey(passwordWa, saltWa, keySizeBytes = 32, ivSizeBytes = 16) {
  const passHex = passwordWa.toHex();
  const saltHex = saltWa.toHex();
  let derivedHex = "";
  let prevHex = "";
  const neededHexLen = (keySizeBytes + ivSizeBytes) * 2;
  while (derivedHex.length < neededHexLen) {
    prevHex = __bridge.hash("MD5", prevHex + passHex + saltHex);
    derivedHex += prevHex;
  }
  const key = encHex.parse(derivedHex.slice(0, keySizeBytes * 2));
  const iv = encHex.parse(derivedHex.slice(keySizeBytes * 2, neededHexLen));
  return { key, iv };
}

function resolveModeName(mode) {
  if (!mode) return "CBC";
  if (typeof mode === "string") return mode.toUpperCase();
  return (mode.name || "CBC").toUpperCase();
}

function resolvePaddingName(padding) {
  if (!padding) return "PKCS5Padding";
  if (typeof padding === "string") return padding;
  return padding.name || "PKCS5Padding";
}

const AES = {
  encrypt(message, keyOrPassphrase, cfg = {}) {
    const msgWa = toWordArray(message);
    const mode = resolveModeName(cfg.mode);
    const padding = resolvePaddingName(cfg.padding);
    let keyWa;
    let ivWa = cfg.iv ? toWordArray(cfg.iv) : null;
    let saltWa = null;

    if (typeof keyOrPassphrase === "string") {
      saltWa = WordArray.random(8);
      const derived = evpBytesToKey(encUtf8.parse(keyOrPassphrase), saltWa);
      keyWa = derived.key;
      ivWa = ivWa || derived.iv;
    } else {
      keyWa = toWordArray(keyOrPassphrase);
    }

    const outHex = __bridge.aes(
      true,
      mode,
      padding,
      keyWa.toHex(),
      ivWa ? ivWa.toHex() : "",
      msgWa.toHex()
    );
    return new CipherParams({
      ciphertext: encHex.parse(outHex),
      key: keyWa,
      iv: ivWa,
      salt: saltWa,
      mode: cfg.mode || modeCBC,
      padding: cfg.padding || padPkcs7
    });
  },

  decrypt(ciphertextOrParams, keyOrPassphrase, cfg = {}) {
    const mode = resolveModeName(cfg.mode);
    const padding = resolvePaddingName(cfg.padding);
    let cp;
    if (ciphertextOrParams instanceof CipherParams) {
      cp = ciphertextOrParams;
    } else if (typeof ciphertextOrParams === "string") {
      const fmt = cfg.format || OpenSSLFormatter;
      cp = fmt.parse(ciphertextOrParams);
    } else if (ciphertextOrParams && ciphertextOrParams.ciphertext) {
      cp = new CipherParams(ciphertextOrParams);
    } else {
      cp = new CipherParams({ ciphertext: toWordArray(ciphertextOrParams) });
    }

    let keyWa;
    let ivWa = cfg.iv ? toWordArray(cfg.iv) : cp.iv;
    if (typeof keyOrPassphrase === "string") {
      if (cp.salt) {
        const derived = evpBytesToKey(encUtf8.parse(keyOrPassphrase), cp.salt);
        keyWa = derived.key;
        ivWa = ivWa || derived.iv;
      } else {
        keyWa = encUtf8.parse(keyOrPassphrase);
      }
    } else {
      keyWa = toWordArray(keyOrPassphrase);
    }

    const outHex = __bridge.aes(
      false,
      mode,
      padding,
      keyWa.toHex(),
      ivWa ? ivWa.toHex() : "",
      cp.ciphertext.toHex()
    );
    return encHex.parse(outHex);
  }
};

module.exports = {
  lib: { WordArray, CipherParams },
  enc: {
    Utf8: encUtf8,
    Hex: encHex,
    Base64: encBase64,
    Latin1: encLatin1
  },
  format: {
    OpenSSL: OpenSSLFormatter,
    Hex: {
      stringify: (cp) => cp.ciphertext.toHex(),
      parse: (str) => new CipherParams({ ciphertext: encHex.parse(str) })
    }
  },
  mode: {
    CBC: modeCBC,
    ECB: modeECB,
    CTR: modeCTR
  },
  pad: {
    Pkcs7: padPkcs7,
    Pkcs5: padPkcs7,
    NoPadding: padNoPadding,
    ZeroPadding: padZeroPadding
  },
  MD5: makeHashFn("MD5"),
  SHA1: makeHashFn("SHA-1"),
  SHA256: makeHashFn("SHA-256"),
  SHA512: makeHashFn("SHA-512"),
  HmacMD5: makeHmacFn("HmacMD5"),
  HmacSHA1: makeHmacFn("HmacSHA1"),
  HmacSHA256: makeHmacFn("HmacSHA256"),
  HmacSHA512: makeHmacFn("HmacSHA512"),
  AES
};
