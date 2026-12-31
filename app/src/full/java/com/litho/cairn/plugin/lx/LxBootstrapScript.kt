package com.litho.cairn.plugin.lx

/**
 * Minimal self-contained `globalThis.lx` 2.0.0 runtime bootstrap for QuickJS.
 * Zero MusicFree shims, zero third-party asset JS files: only the standard LX 2.0 protocol
 * (`EVENT_NAMES`, `currentScriptInfo`, `on`, `send('inited', ...)`, `request`, `utils.{buffer,crypto,zlib}`)
 * plus minimal JS runtime globals (`Buffer`, `URL`, `URLSearchParams`, `TextEncoder/Decoder`, `setTimeout`).
 */
internal const val LX_BOOTSTRAP_JS = """
(function (global) {
  "use strict";

  const __native = global.__lxNative;
  const __host = global.__lxHost;
  try {
    const descN = Object.getOwnPropertyDescriptor(global, "__lxNative");
    if (descN && descN.configurable) delete global.__lxNative;
    const descH = Object.getOwnPropertyDescriptor(global, "__lxHost");
    if (descH && descH.configurable) delete global.__lxHost;
  } catch (_) {}

  const B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  const B64_LOOKUP = new Uint8Array(256);
  B64_LOOKUP.fill(255);
  for (let i = 0; i < B64_CHARS.length; i++) {
    B64_LOOKUP[B64_CHARS.charCodeAt(i)] = i;
  }

  function bytesToBase64(bytes) {
    let out = "";
    const len = bytes.length;
    for (let i = 0; i < len; i += 3) {
      const b0 = bytes[i];
      const b1 = i + 1 < len ? bytes[i + 1] : 0;
      const b2 = i + 2 < len ? bytes[i + 2] : 0;
      const triplet = (b0 << 16) | (b1 << 8) | b2;
      out += B64_CHARS[(triplet >> 18) & 63];
      out += B64_CHARS[(triplet >> 12) & 63];
      out += i + 1 < len ? B64_CHARS[(triplet >> 6) & 63] : "=";
      out += i + 2 < len ? B64_CHARS[triplet & 63] : "=";
    }
    return out;
  }

  function base64ToBytes(str) {
    const clean = String(str || "").replace(/[\r\n\s]/g, "").replace(/-/g, "+").replace(/_/g, "/");
    const pad = clean.endsWith("==") ? 2 : clean.endsWith("=") ? 1 : 0;
    const len = clean.length;
    const out = new Uint8Array(Math.max(0, (len * 3) / 4 - pad));
    let p = 0;
    for (let i = 0; i < len; i += 4) {
      const c0 = B64_LOOKUP[clean.charCodeAt(i) & 255];
      const c1 = B64_LOOKUP[clean.charCodeAt(i + 1) & 255];
      const c2 = i + 2 < len && clean[i + 2] !== "=" ? B64_LOOKUP[clean.charCodeAt(i + 2) & 255] : 0;
      const c3 = i + 3 < len && clean[i + 3] !== "=" ? B64_LOOKUP[clean.charCodeAt(i + 3) & 255] : 0;
      if (c0 === 255 || c1 === 255) break;
      const triplet = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
      if (p < out.length) out[p++] = (triplet >> 16) & 255;
      if (p < out.length) out[p++] = (triplet >> 8) & 255;
      if (p < out.length) out[p++] = triplet & 255;
    }
    return out;
  }

  function utf8ToBytes(str) {
    const s = String(str);
    const out = [];
    for (let i = 0; i < s.length; i++) {
      let code = s.charCodeAt(i);
      if (code < 0x80) {
        out.push(code);
      } else if (code < 0x800) {
        out.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f));
      } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < s.length) {
        const next = s.charCodeAt(++i);
        code = 0x10000 + (((code & 0x3ff) << 10) | (next & 0x3ff));
        out.push(
          0xf0 | (code >> 18),
          0x80 | ((code >> 12) & 0x3f),
          0x80 | ((code >> 6) & 0x3f),
          0x80 | (code & 0x3f)
        );
      } else {
        out.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f));
      }
    }
    return new Uint8Array(out);
  }

  function bytesToUtf8(bytes) {
    let out = "";
    for (let i = 0; i < bytes.length; ) {
      const b0 = bytes[i++];
      if (b0 < 0x80) {
        out += String.fromCharCode(b0);
      } else if ((b0 & 0xe0) === 0xc0 && i < bytes.length) {
        const b1 = bytes[i++];
        out += String.fromCharCode(((b0 & 0x1f) << 6) | (b1 & 0x3f));
      } else if ((b0 & 0xf0) === 0xe0 && i + 1 < bytes.length) {
        const b1 = bytes[i++];
        const b2 = bytes[i++];
        out += String.fromCharCode(((b0 & 0x0f) << 12) | ((b1 & 0x3f) << 6) | (b2 & 0x3f));
      } else if ((b0 & 0xf8) === 0xf0 && i + 2 < bytes.length) {
        const b1 = bytes[i++];
        const b2 = bytes[i++];
        const b3 = bytes[i++];
        let cp = ((b0 & 0x07) << 18) | ((b1 & 0x3f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f);
        cp -= 0x10000;
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      } else {
        out += "\ufffd";
      }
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

  function bytesToHex(bytes) {
    let out = "";
    for (let i = 0; i < bytes.length; i++) {
      out += (bytes[i] & 0xff).toString(16).padStart(2, "0");
    }
    return out;
  }

  function anyToHex(val) {
    if (val === undefined || val === null) return "";
    if (val instanceof Uint8Array) return bytesToHex(val);
    if (Array.isArray(val)) return bytesToHex(new Uint8Array(val));
    return bytesToHex(utf8ToBytes(String(val)));
  }

  class LxBuffer extends Uint8Array {
    toString(encoding = "utf8", start = 0, end = this.length) {
      const slice = start === 0 && end === this.length ? this : this.subarray(start, end);
      const enc = String(encoding || "utf8").toLowerCase().replace("-", "");
      if (enc === "hex") return bytesToHex(slice);
      if (enc === "base64" || enc === "base64url") return bytesToBase64(slice);
      if (enc === "latin1" || enc === "binary") {
        let s = "";
        for (let i = 0; i < slice.length; i++) s += String.fromCharCode(slice[i]);
        return s;
      }
      return bytesToUtf8(slice);
    }

    static from(value, encoding = "utf8") {
      if (value instanceof LxBuffer) return new LxBuffer(value);
      if (value instanceof Uint8Array || Array.isArray(value)) return new LxBuffer(value);
      if (value instanceof ArrayBuffer) return new LxBuffer(new Uint8Array(value));
      const str = String(value ?? "");
      const enc = String(encoding || "utf8").toLowerCase().replace("-", "");
      if (enc === "hex") return new LxBuffer(hexToBytes(str));
      if (enc === "base64" || enc === "base64url") return new LxBuffer(base64ToBytes(str));
      if (enc === "latin1" || enc === "binary") {
        const arr = new LxBuffer(str.length);
        for (let i = 0; i < str.length; i++) arr[i] = str.charCodeAt(i) & 0xff;
        return arr;
      }
      return new LxBuffer(utf8ToBytes(str));
    }

    static alloc(size, fill = 0) {
      const buf = new LxBuffer(size);
      if (fill !== 0) buf.fill(typeof fill === "number" ? fill & 0xff : 0);
      return buf;
    }

    static allocUnsafe(size) {
      return new LxBuffer(size);
    }

    static concat(list, totalLength) {
      let len = totalLength;
      if (typeof len !== "number") {
        len = 0;
        for (const item of list) len += item.length;
      }
      const out = new LxBuffer(len);
      let offset = 0;
      for (const item of list) {
        if (offset >= len) break;
        const copyLen = Math.min(item.length, len - offset);
        out.set(copyLen === item.length ? item : item.subarray(0, copyLen), offset);
        offset += copyLen;
      }
      return out;
    }

    static isBuffer(obj) {
      return obj instanceof LxBuffer || obj instanceof Uint8Array;
    }
  }

  if (typeof global.Buffer === "undefined") global.Buffer = LxBuffer;
  if (typeof global.global === "undefined") global.global = global;
  if (typeof global.window === "undefined") global.window = global;
  if (typeof global.self === "undefined") global.self = global;

  if (typeof global.atob === "undefined") {
    global.atob = (b64) => {
      const bytes = base64ToBytes(b64);
      let s = "";
      for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      return s;
    };
  }
  if (typeof global.btoa === "undefined") {
    global.btoa = (bin) => {
      const s = String(bin);
      const bytes = new Uint8Array(s.length);
      for (let i = 0; i < s.length; i++) bytes[i] = s.charCodeAt(i) & 0xff;
      return bytesToBase64(bytes);
    };
  }

  if (typeof global.TextEncoder === "undefined") {
    global.TextEncoder = class TextEncoder {
      encode(input = "") { return utf8ToBytes(String(input)); }
    };
  }
  if (typeof global.TextDecoder === "undefined") {
    global.TextDecoder = class TextDecoder {
      decode(input) {
        if (!input) return "";
        const bytes = input instanceof Uint8Array ? input : new Uint8Array(input.buffer || input);
        return bytesToUtf8(bytes);
      }
    };
  }

  class LxURLSearchParams {
    constructor(init) {
      this._entries = [];
      if (!init) return;
      if (typeof init === "string") {
        const clean = init.startsWith("?") ? init.slice(1) : init;
        if (!clean) return;
        for (const part of clean.split("&")) {
          if (!part) continue;
          const idx = part.indexOf("=");
          const k = decodeURIComponent((idx >= 0 ? part.slice(0, idx) : part).replace(/\+/g, " "));
          const v = decodeURIComponent((idx >= 0 ? part.slice(idx + 1) : "").replace(/\+/g, " "));
          this._entries.push([k, v]);
        }
      } else if (Array.isArray(init)) {
        for (const pair of init) {
          if (pair && pair.length >= 2) this._entries.push([String(pair[0]), String(pair[1])]);
        }
      } else if (typeof init === "object") {
        for (const [k, v] of Object.entries(init)) {
          if (v !== undefined && v !== null) this._entries.push([k, String(v)]);
        }
      }
    }
    append(k, v) { this._entries.push([String(k), String(v)]); }
    set(k, v) {
      const key = String(k);
      this._entries = this._entries.filter(([ek]) => ek !== key);
      this._entries.push([key, String(v)]);
    }
    get(k) {
      const found = this._entries.find(([ek]) => ek === String(k));
      return found ? found[1] : null;
    }
    getAll(k) { return this._entries.filter(([ek]) => ek === String(k)).map(([, v]) => v); }
    has(k) { return this._entries.some(([ek]) => ek === String(k)); }
    delete(k) { this._entries = this._entries.filter(([ek]) => ek !== String(k)); }
    forEach(cb, thisArg) { this._entries.forEach(([k, v]) => cb.call(thisArg, v, k, this)); }
    entries() { return this._entries[Symbol.iterator](); }
    [Symbol.iterator]() { return this.entries(); }
    toString() {
      return this._entries
        .map(([k, v]) => encodeURIComponent(k) + "=" + encodeURIComponent(v))
        .join("&");
    }
  }

  class LxURL {
    constructor(input, base) {
      let full = String(input);
      if (base && !/^[a-zA-Z][a-zA-Z\d+\-.]*:/.test(full)) {
        const b = new LxURL(base);
        if (full.startsWith("//")) full = b.protocol + full;
        else if (full.startsWith("/")) full = b.origin + full;
        else full = b.origin + b.pathname.replace(/[^/]*$/, "") + full;
      }
      const m = full.match(/^([a-zA-Z][a-zA-Z\d+\-.]*:)\/\/([^/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$/);
      if (!m) throw new TypeError("Invalid URL: " + input);
      this.protocol = m[1].toLowerCase();
      const authHost = m[2].split("@").pop();
      const hostMatch = authHost.match(/^(\[[^\]]+\]|[^:]+)(?::(\d+))?$/);
      this.hostname = hostMatch ? hostMatch[1] : authHost;
      this.port = hostMatch && hostMatch[2] ? hostMatch[2] : "";
      this.host = this.port ? this.hostname + ":" + this.port : this.hostname;
      this.origin = this.protocol + "//" + this.host;
      this.pathname = m[3] || "/";
      this.search = m[4] || "";
      this.hash = m[5] || "";
      this.searchParams = new LxURLSearchParams(this.search);
    }
    toString() {
      const q = this.searchParams.toString();
      return this.origin + this.pathname + (q ? "?" + q : "") + this.hash;
    }
  }

  if (typeof global.URLSearchParams === "undefined") global.URLSearchParams = LxURLSearchParams;
  if (typeof global.URL === "undefined") global.URL = LxURL;

  // Real async timers backed by cancellable native coroutine delay
  let nextTimerId = 1;
  const activeTimers = new Set();
  global.setTimeout = function (fn, ms) {
    const id = nextTimerId++;
    activeTimers.add(id);
    const delayMs = Math.max(0, Number(ms) || 0);
    const args = Array.prototype.slice.call(arguments, 2);
    __native.delay(id, delayMs).then((fired) => {
      if (fired === false || !activeTimers.has(id)) {
        activeTimers.delete(id);
        return;
      }
      activeTimers.delete(id);
      if (typeof fn === "function") fn.apply(undefined, args);
    });
    return id;
  };
  global.clearTimeout = function (id) {
    if (!activeTimers.delete(id)) return;
    try {
      if (typeof __native.cancelDelay === "function") {
        __native.cancelDelay(id);
      }
    } catch (_) {}
  };
  const activeIntervals = new Map();
  global.setInterval = function (fn, ms) {
    const intervalId = nextTimerId++;
    const delayMs = Math.max(16, Number(ms) || 0);
    const args = Array.prototype.slice.call(arguments, 2);
    function scheduleNext() {
      if (!activeIntervals.has(intervalId)) return;
      const tickId = nextTimerId++;
      activeIntervals.set(intervalId, tickId);
      __native.delay(tickId, delayMs).then((fired) => {
        if (fired === false || !activeIntervals.has(intervalId)) {
          activeIntervals.delete(intervalId);
          return;
        }
        if (typeof fn === "function") fn.apply(undefined, args);
        scheduleNext();
      });
    }
    activeIntervals.set(intervalId, 0);
    scheduleNext();
    return intervalId;
  };
  global.clearInterval = function (intervalId) {
    const tickId = activeIntervals.get(intervalId);
    if (tickId === undefined) return;
    activeIntervals.delete(intervalId);
    if (tickId > 0) {
      try {
        if (typeof __native.cancelDelay === "function") {
          __native.cancelDelay(tickId);
        }
      } catch (_) {}
    }
  };

  function normalizeHeadersMap(headersObj) {
    const out = {};
    if (!headersObj || typeof headersObj !== "object") return out;
    for (const [k, v] of Object.entries(headersObj)) {
      if (v !== undefined && v !== null) out[String(k)] = String(v);
    }
    return out;
  }

  function findHeaderInsensitive(headers, name) {
    const target = name.toLowerCase();
    for (const [k, v] of Object.entries(headers || {})) {
      if (k.toLowerCase() === target) return v;
    }
    return undefined;
  }

  function serializeBody(data, headers) {
    if (data === undefined || data === null) return undefined;
    if (typeof data === "string") return data;
    if (data instanceof LxURLSearchParams) {
      if (!findHeaderInsensitive(headers, "Content-Type")) {
        headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
      }
      return data.toString();
    }
    const ct = (findHeaderInsensitive(headers, "Content-Type") || "").toLowerCase();
    if (ct.includes("application/x-www-form-urlencoded") && typeof data === "object") {
      return new LxURLSearchParams(data).toString();
    }
    if (typeof data === "object") {
      if (!ct) headers["Content-Type"] = "application/json;charset=utf-8";
      return JSON.stringify(data);
    }
    return String(data);
  }

  function parseLxAesMode(rawMode) {
    const clean = String(rawMode || "aes-128-cbc").trim().toLowerCase();
    if (clean.includes("ecb")) return "ECB";
    if (clean.includes("ctr")) return "CTR";
    return "CBC";
  }

  const EVENT_NAMES = {
    inited: "inited",
    request: "request",
    updateAlert: "updateAlert"
  };

  let initResolve = null;
  let initReject = null;
  let initSettled = false;
  let initPayload = null;
  const initPromise = new Promise((res, rej) => {
    initResolve = res;
    initReject = rej;
  });

  const lxState = {
    requestHandler: null,
    listeners: Object.create(null)
  };

  let nextHttpReqId = 1;

  global.lx = {
    version: "2.0.0",
    env: "mobile",
    EVENT_NAMES,
    currentScriptInfo: {
      name: "",
      description: "",
      version: "",
      author: "",
      homepage: "",
      rawScript: ""
    },
    on(eventName, handler) {
      if (typeof handler !== "function") return;
      if (eventName === EVENT_NAMES.request) {
        lxState.requestHandler = handler;
      }
      lxState.listeners[eventName] = handler;
    },
    send(eventName, data) {
      if (eventName === EVENT_NAMES.inited) {
        const payload = (data && typeof data === "object") ? data : {};
        initPayload = payload;
        if (!initSettled) {
          initSettled = true;
          if (payload.status === false) {
            const msg = String(payload.message || payload.error || "音源初始化失败");
            initReject(new Error(msg));
          } else {
            initResolve(payload);
          }
        }
      }
      return Promise.resolve();
    },
    request(url, optionsOrCallback, maybeCallback) {
      let options = {};
      let callback = maybeCallback;
      if (typeof optionsOrCallback === "function") {
        callback = optionsOrCallback;
      } else if (optionsOrCallback && typeof optionsOrCallback === "object") {
        options = optionsOrCallback;
      }

      const reqId = nextHttpReqId++;
      let cancelled = false;
      const method = String(options.method || "GET").toUpperCase();
      const headers = normalizeHeadersMap(options.headers);
      let bodyData = options.body;
      if (bodyData === undefined && options.form !== undefined) {
        if (!findHeaderInsensitive(headers, "Content-Type")) {
          headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
        }
        bodyData = typeof options.form === "string"
          ? options.form
          : new LxURLSearchParams(options.form).toString();
      }
      if (bodyData === undefined && options.formUrlEncoded !== undefined) {
        if (!findHeaderInsensitive(headers, "Content-Type")) {
          headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
        }
        bodyData = typeof options.formUrlEncoded === "string"
          ? options.formUrlEncoded
          : new LxURLSearchParams(options.formUrlEncoded).toString();
      }
      const serializedBody = serializeBody(bodyData, headers);
      const timeoutMs = Number(options.timeout) || 0;
      const followMax = (options.follow_max === 0 || options.followRedirect === false) ? 0 : -1;

      __native.httpRequest(
        reqId,
        String(url || ""),
        JSON.stringify({ method, headers, body: serializedBody, timeout: timeoutMs, followMax })
      ).then((raw) => {
        if (cancelled) return;
        const res = JSON.parse(raw);
        if (res.status === 0 && res.error) {
          const err = new Error(res.error);
          err.code = "ERR_NETWORK";
          if (typeof callback === "function") callback(err, null, null);
          return;
        }
        const rawText = typeof res.body === "string" ? res.body : "";
        let parsedBody = rawText;
        const trimmed = rawText.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
          try { parsedBody = JSON.parse(trimmed); } catch (_) { parsedBody = rawText; }
        }
        const resp = {
          status: Number(res.status || 0),
          statusCode: Number(res.status || 0),
          statusMessage: String(res.statusText || ""),
          headers: res.headers || {},
          body: parsedBody,
          raw: rawText
        };
        if (typeof callback === "function") callback(null, resp, parsedBody);
      }).catch((err) => {
        if (cancelled) return;
        if (typeof callback === "function") callback(err, null, null);
      });

      return function cancelRequest() {
        if (cancelled) return;
        cancelled = true;
        try {
          if (typeof __native.cancelHttp === "function") {
            __native.cancelHttp(reqId);
          }
        } catch (_) {}
      };
    },
    utils: {
      buffer: {
        from(data, encoding) {
          return LxBuffer.from(data, encoding);
        },
        bufToString(buf, format = "utf8") {
          if (buf instanceof LxBuffer) return buf.toString(format);
          if (buf instanceof Uint8Array || Array.isArray(buf)) return LxBuffer.from(buf).toString(format);
          return String(buf ?? "");
        }
      },
      crypto: {
        md5(str) {
          return __native.hash("MD5", anyToHex(str));
        },
        randomBytes(size) {
          return LxBuffer.from(__native.randomBytesHex(Number(size) || 0), "hex");
        },
        aesEncrypt(buffer, mode, key, iv) {
          const aesMode = parseLxAesMode(mode);
          const outHex = __native.aes(true, aesMode, "PKCS7", anyToHex(key), iv ? anyToHex(iv) : "", anyToHex(buffer));
          return LxBuffer.from(outHex, "hex");
        },
        rsaEncrypt(buffer, key) {
          const outHex = __native.rsaEncryptHex(anyToHex(buffer), String(key || ""), "NoPadding");
          return LxBuffer.from(outHex, "hex");
        }
      },
      zlib: {
        inflate(buffer) {
          return Promise.resolve(LxBuffer.from(__native.zlibInflateHex(anyToHex(buffer)), "hex"));
        },
        deflate(buffer) {
          return Promise.resolve(LxBuffer.from(__native.zlibDeflateHex(anyToHex(buffer)), "hex"));
        }
      }
    }
  };

  global.__lxBootAndAwaitInit = function (callId, scriptText, scriptInfoJson) {
    (async () => {
      try {
        const info = JSON.parse(scriptInfoJson || "{}");
        Object.assign(global.lx.currentScriptInfo, info, { rawScript: String(scriptText || "") });
        const fn = new Function(String(scriptText || ""));
        const maybePromise = fn();
        if (maybePromise && typeof maybePromise.then === "function") {
          await maybePromise;
        }
        const payload = await initPromise;
        if (typeof lxState.requestHandler !== "function") {
          throw new Error("脚本未通过 lx.on('request', ...) 注册请求处理器");
        }
        __host.complete(callId, JSON.stringify(payload || {}));
      } catch (err) {
        const msg = (err && (err.stack || err.message)) ? String(err.stack || err.message) : String(err);
        __host.fail(callId, msg);
      }
    })();
  };

  global.__lxInvokeRequest = function (callId, source, action, type, musicInfoJson) {
    (async () => {
      try {
        await initPromise;
        if (typeof lxState.requestHandler !== "function") {
          throw new Error("未注册 lx.on('request') 处理器");
        }
        const musicInfo = JSON.parse(musicInfoJson || "{}");
        const info = (action === "musicUrl")
          ? { type: String(type || "320k"), musicInfo }
          : { musicInfo };
        const res = await lxState.requestHandler({
          source: String(source || ""),
          action: String(action || "musicUrl"),
          info
        });
        __host.complete(callId, JSON.stringify(res ?? null));
      } catch (err) {
        const msg = (err && (err.stack || err.message)) ? String(err.stack || err.message) : String(err);
        __host.fail(callId, msg);
      }
    })();
  };

  try {
    global.eval = function disabledEval() {
      throw new Error("eval is disabled in Cairn LX sandbox");
    };
  } catch (_) {}
})(globalThis);
"""
