(function (global) {
  "use strict";

  const __bridge = global.__cairnBridge;
  try {
    const bridgeDesc = Object.getOwnPropertyDescriptor(global, "__cairnBridge");
    if (bridgeDesc && bridgeDesc.configurable) {
      delete global.__cairnBridge;
    } else if (bridgeDesc && bridgeDesc.writable) {
      global.__cairnBridge = undefined;
    }
  } catch (_) {}

  const __compile = Function;

  // --- Base64 & UTF-8 helpers (pure JS fallback + native bridge) ---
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

  // --- Buffer Polyfill ---
  class CairnBuffer extends Uint8Array {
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
      if (value instanceof CairnBuffer) return new CairnBuffer(value);
      if (value instanceof Uint8Array || Array.isArray(value)) return new CairnBuffer(value);
      if (value instanceof ArrayBuffer) return new CairnBuffer(new Uint8Array(value));
      const str = String(value ?? "");
      const enc = String(encoding || "utf8").toLowerCase().replace("-", "");
      if (enc === "hex") return new CairnBuffer(hexToBytes(str));
      if (enc === "base64" || enc === "base64url") return new CairnBuffer(base64ToBytes(str));
      if (enc === "latin1" || enc === "binary") {
        const arr = new CairnBuffer(str.length);
        for (let i = 0; i < str.length; i++) arr[i] = str.charCodeAt(i) & 0xff;
        return arr;
      }
      return new CairnBuffer(utf8ToBytes(str));
    }

    static alloc(size, fill = 0) {
      const buf = new CairnBuffer(size);
      if (fill !== 0) buf.fill(typeof fill === "number" ? fill & 0xff : 0);
      return buf;
    }

    static allocUnsafe(size) {
      return new CairnBuffer(size);
    }

    static concat(list, totalLength) {
      let len = totalLength;
      if (typeof len !== "number") {
        len = 0;
        for (const item of list) len += item.length;
      }
      const out = new CairnBuffer(len);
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
      return obj instanceof CairnBuffer || obj instanceof Uint8Array;
    }
  }

  if (typeof global.Buffer === "undefined") {
    global.Buffer = CairnBuffer;
  }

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

  // --- URLSearchParams & URL Polyfills ---
  class CairnURLSearchParams {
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
          if (v !== undefined) this._entries.push([k, String(v)]);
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

  class CairnURL {
    constructor(input, base) {
      let full = String(input);
      if (base && !/^[a-zA-Z][a-zA-Z\d+\-.]*:/.test(full)) {
        const b = new CairnURL(base);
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
      this.host = this.port ? `${this.hostname}:${this.port}` : this.hostname;
      this.origin = `${this.protocol}//${this.host}`;
      this.pathname = m[3] || "/";
      this.search = m[4] || "";
      this.hash = m[5] || "";
      this.searchParams = new CairnURLSearchParams(this.search);
    }
    toString() {
      const q = this.searchParams.toString();
      const searchStr = q ? "?" + q : "";
      return `${this.origin}${this.pathname}${searchStr}${this.hash}`;
    }
  }

  if (typeof global.URLSearchParams === "undefined") global.URLSearchParams = CairnURLSearchParams;
  if (typeof global.URL === "undefined") global.URL = CairnURL;

  // --- Shared HTTP Request Helper ---
  function normalizeHeadersMap(headersObj) {
    const out = {};
    if (!headersObj) return out;
    if (typeof headersObj.forEach === "function" && typeof headersObj.get === "function") {
      headersObj.forEach((v, k) => { out[String(k)] = String(v); });
      return out;
    }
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

  function appendQueryParams(url, params, paramsSerializer) {
    if (!params) return url;
    let query = "";
    if (typeof paramsSerializer === "function") {
      query = paramsSerializer(params);
    } else if (typeof paramsSerializer === "object" && typeof paramsSerializer.serialize === "function") {
      query = paramsSerializer.serialize(params);
    } else if (params instanceof CairnURLSearchParams || (typeof URLSearchParams !== "undefined" && params instanceof URLSearchParams)) {
      query = params.toString();
    } else if (typeof params === "string") {
      query = params;
    } else if (typeof params === "object") {
      const parts = [];
      for (const [k, v] of Object.entries(params)) {
        if (v === undefined || v === null) continue;
        if (Array.isArray(v)) {
          for (const item of v) {
            if (item !== undefined && item !== null) {
              parts.push(encodeURIComponent(k) + "=" + encodeURIComponent(String(item)));
            }
          }
        } else {
          parts.push(encodeURIComponent(k) + "=" + encodeURIComponent(String(v)));
        }
      }
      query = parts.join("&");
    }
    if (!query) return url;
    const hashIdx = url.indexOf("#");
    const base = hashIdx >= 0 ? url.slice(0, hashIdx) : url;
    const hash = hashIdx >= 0 ? url.slice(hashIdx) : "";
    const sep = base.includes("?") ? (base.endsWith("?") || base.endsWith("&") ? "" : "&") : "?";
    return base + sep + query + hash;
  }

  function serializeBody(data, headers) {
    if (data === undefined || data === null) return undefined;
    if (typeof data === "string") return data;
    if (data instanceof CairnURLSearchParams || (typeof URLSearchParams !== "undefined" && data instanceof URLSearchParams)) {
      if (!findHeaderInsensitive(headers, "Content-Type")) {
        headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
      }
      return data.toString();
    }
    const ct = (findHeaderInsensitive(headers, "Content-Type") || "").toLowerCase();
    if (ct.includes("application/x-www-form-urlencoded") && typeof data === "object") {
      return new CairnURLSearchParams(data).toString();
    }
    if (typeof data === "object") {
      if (!ct) headers["Content-Type"] = "application/json;charset=utf-8";
      return JSON.stringify(data);
    }
    return String(data);
  }

  async function executeNativeHttp(url, method, headers, body) {
    const raw = await global.http.request(url, JSON.stringify({
      method: method || "GET",
      headers: headers || {},
      body: body
    }));
    const parsed = JSON.parse(raw);
    if (parsed.status === 0 && parsed.error) {
      const err = new Error(parsed.error);
      err.code = "ERR_NETWORK";
      throw err;
    }
    return parsed;
  }

  // --- Fetch Shim ---
  if (typeof global.fetch === "undefined") {
    global.fetch = async function fetch(input, init = {}) {
      const url = typeof input === "string" ? input : (input && input.url ? input.url : String(input));
      const method = (init.method || (input && input.method) || "GET").toUpperCase();
      const headers = normalizeHeadersMap(init.headers || (input && input.headers));
      const body = serializeBody(init.body, headers);

      const res = await executeNativeHttp(url, method, headers, body);
      const resHeaders = res.headers || {};
      const headerAccessor = {
        get(name) {
          const val = findHeaderInsensitive(resHeaders, String(name));
          if (Array.isArray(val)) return val.join(", ");
          return val !== undefined ? String(val) : null;
        },
        has(name) {
          return findHeaderInsensitive(resHeaders, String(name)) !== undefined;
        },
        forEach(cb, thisArg) {
          for (const [k, v] of Object.entries(resHeaders)) {
            cb.call(thisArg, Array.isArray(v) ? v.join(", ") : String(v), k, headerAccessor);
          }
        },
        entries() {
          return Object.entries(resHeaders).map(([k, v]) => [k, Array.isArray(v) ? v.join(", ") : String(v)])[Symbol.iterator]();
        }
      };

      const bodyText = typeof res.body === "string" ? res.body : "";
      const makeResponse = () => ({
        ok: Boolean(res.ok),
        status: Number(res.status || 0),
        statusText: String(res.statusText || ""),
        url: String(res.url || url),
        headers: headerAccessor,
        async text() { return bodyText; },
        async json() { return JSON.parse(bodyText); },
        clone() { return makeResponse(); }
      });
      return makeResponse();
    };
  }

  // --- Axios Shim ---
  function createAxiosInstance(defaultConfig = {}) {
    async function request(configOrUrl, maybeConfig) {
      let config;
      if (typeof configOrUrl === "string") {
        config = Object.assign({}, maybeConfig || {}, { url: configOrUrl });
      } else {
        config = Object.assign({}, configOrUrl || {});
      }

      const mergedDefaults = Object.assign({}, axiosInstance.defaults, defaultConfig);
      const method = (config.method || mergedDefaults.method || "GET").toUpperCase();
      const headers = Object.assign(
        {},
        normalizeHeadersMap(mergedDefaults.headers && mergedDefaults.headers.common),
        normalizeHeadersMap(mergedDefaults.headers && mergedDefaults.headers[method.toLowerCase()]),
        normalizeHeadersMap(mergedDefaults.headers),
        normalizeHeadersMap(config.headers)
      );
      // Clean nested method buckets if copied from defaults.headers
      for (const bucket of ["common", "get", "post", "put", "delete", "head", "patch"]) {
        if (typeof headers[bucket] === "object") delete headers[bucket];
      }

      let url = config.url || "";
      const baseURL = config.baseURL !== undefined ? config.baseURL : mergedDefaults.baseURL;
      if (baseURL && !/^https?:\/\//i.test(url)) {
        url = baseURL.replace(/\/+$/, "") + "/" + url.replace(/^\/+/, "");
      }
      url = appendQueryParams(url, config.params || mergedDefaults.params, config.paramsSerializer || mergedDefaults.paramsSerializer);

      const body = serializeBody(config.data !== undefined ? config.data : config.body, headers);
      const res = await executeNativeHttp(url, method, headers, body);
      const rawBody = typeof res.body === "string" ? res.body : "";

      let data = rawBody;
      const responseType = (config.responseType || "").toLowerCase();
      if (responseType === "arraybuffer" || responseType === "buffer") {
        data = CairnBuffer.from(rawBody, "utf8");
      } else if (responseType !== "text") {
        const trimmed = rawBody.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
          try { data = JSON.parse(trimmed); } catch (_) { data = rawBody; }
        }
      }

      const response = {
        data,
        status: Number(res.status || 0),
        statusText: String(res.statusText || ""),
        headers: res.headers || {},
        config
      };

      const validateStatus = config.validateStatus || mergedDefaults.validateStatus || ((s) => s >= 200 && s < 300);
      if (!validateStatus(response.status)) {
        const err = new Error("Request failed with status code " + response.status);
        err.response = response;
        err.config = config;
        err.status = response.status;
        err.isAxiosError = true;
        throw err;
      }
      return response;
    }

    const axiosInstance = function (configOrUrl, maybeConfig) {
      return request(configOrUrl, maybeConfig);
    };
    axiosInstance.defaults = Object.assign({ headers: { common: {} } }, defaultConfig);
    axiosInstance.request = request;
    axiosInstance.get = (url, cfg) => request(Object.assign({}, cfg, { method: "GET", url }));
    axiosInstance.delete = (url, cfg) => request(Object.assign({}, cfg, { method: "DELETE", url }));
    axiosInstance.head = (url, cfg) => request(Object.assign({}, cfg, { method: "HEAD", url }));
    axiosInstance.post = (url, data, cfg) => request(Object.assign({}, cfg, { method: "POST", url, data }));
    axiosInstance.put = (url, data, cfg) => request(Object.assign({}, cfg, { method: "PUT", url, data }));
    axiosInstance.patch = (url, data, cfg) => request(Object.assign({}, cfg, { method: "PATCH", url, data }));
    axiosInstance.create = (cfg) => createAxiosInstance(cfg);
    axiosInstance.isAxiosError = (err) => Boolean(err && err.isAxiosError);
    axiosInstance.all = (promises) => Promise.all(promises);
    axiosInstance.spread = (cb) => (arr) => cb.apply(null, arr);
    axiosInstance.default = axiosInstance;
    return axiosInstance;
  }

  const axiosShim = createAxiosInstance();

  // --- Environment Variables & Cairn Global ---
  let userVarsCache = null;
  function getUserVariables() {
    if (userVarsCache === null) {
      try {
        userVarsCache = JSON.parse(__bridge.getEnvJson() || "{}");
      } catch (_) {
        userVarsCache = {};
      }
    }
    return Object.assign({}, userVarsCache);
  }

  function setUserVariable(key, value) {
    const k = String(key || "").trim();
    if (!k) return;
    if (userVarsCache === null) getUserVariables();
    if (value === undefined || value === null || value === "") {
      delete userVarsCache[k];
      if (typeof __bridge.removeEnvVar === "function") {
        __bridge.removeEnvVar(k);
      }
    } else {
      const v = String(value);
      userVarsCache[k] = v;
      if (typeof __bridge.setEnvVar === "function") {
        __bridge.setEnvVar(k, v);
      }
    }
  }

  function setUserVariables(map) {
    if (!map || typeof map !== "object") return;
    if (userVarsCache === null) getUserVariables();
    const sanitized = {};
    for (const [k, v] of Object.entries(map)) {
      const trimmed = String(k || "").trim();
      if (!trimmed) continue;
      if (v === undefined || v === null || v === "") {
        delete userVarsCache[trimmed];
        sanitized[trimmed] = "";
      } else {
        const str = String(v);
        userVarsCache[trimmed] = str;
        sanitized[trimmed] = str;
      }
    }
    if (typeof __bridge.setEnvVarsJson === "function") {
      __bridge.setEnvVarsJson(JSON.stringify(sanitized));
    }
  }

  function removeUserVariable(key) {
    setUserVariable(key, "");
  }

  global.env = {
    getUserVariables,
    setUserVariable,
    setUserVariables,
    removeUserVariable,
    os: "android"
  };

  global.process = global.process || {};
  global.process.env = new Proxy({}, {
    get(_, prop) {
      const vars = getUserVariables();
      return vars[prop];
    },
    ownKeys() { return Object.keys(getUserVariables()); },
    getOwnPropertyDescriptor(_, prop) {
      const vars = getUserVariables();
      if (Object.prototype.hasOwnProperty.call(vars, prop)) {
        return { enumerable: true, configurable: true, value: vars[prop] };
      }
      return undefined;
    }
  });

  const cairnCrypto = {
    md5: (s) => global.crypto.md5(s),
    base64Encode: (s) => global.crypto.base64Encode(s),
    base64Decode: (s) => global.crypto.base64Decode(s),
    rsaEncryptHex: (dataHex, publicKey, padding = "NoPadding") =>
      __bridge.rsaEncryptHex(String(dataHex || ""), String(publicKey || ""), String(padding || "NoPadding"))
  };

  // Common global aliases & Web/Node polyfills expected by bundled plugins
  if (typeof global.global === "undefined") global.global = global;
  if (typeof global.window === "undefined") global.window = global;
  if (typeof global.self === "undefined") global.self = global;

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

  if (typeof global.setTimeout === "undefined") {
    global.setTimeout = function (fn) {
      if (typeof fn === "function") Promise.resolve().then(() => fn());
      return 0;
    };
  }
  if (typeof global.clearTimeout === "undefined") {
    global.clearTimeout = function () {};
  }

  function anyToHex(val) {
    if (val === undefined || val === null) return "";
    if (val instanceof Uint8Array) return bytesToHex(val);
    if (Array.isArray(val)) return bytesToHex(new Uint8Array(val));
    return bytesToHex(utf8ToBytes(String(val)));
  }

  function attachDefaultExport(exported) {
    if (exported && (typeof exported === "object" || typeof exported === "function") && !("default" in exported)) {
      try {
        Object.defineProperty(exported, "default", {
          value: exported,
          enumerable: false,
          configurable: true
        });
      } catch (_) {}
    }
    return exported;
  }

  // --- Node `crypto` compatible shim ---
  function createNodeCryptoShim() {
    function normalizeHashAlgo(algo) {
      return String(algo || "sha256").toUpperCase().replace(/[^A-Z0-9]/g, "");
    }
    return {
      createHash(algo) {
        const chunks = [];
        return {
          update(data, enc) {
            if (typeof data === "string") chunks.push(CairnBuffer.from(data, enc || "utf8"));
            else if (data instanceof Uint8Array) chunks.push(data);
            return this;
          },
          digest(enc) {
            const merged = CairnBuffer.concat(chunks);
            const hex = __bridge.hash(normalizeHashAlgo(algo), bytesToHex(merged));
            const out = CairnBuffer.from(hex, "hex");
            return enc ? out.toString(enc) : out;
          }
        };
      },
      createHmac(algo, key) {
        const chunks = [];
        const keyHex = anyToHex(key);
        return {
          update(data, enc) {
            if (typeof data === "string") chunks.push(CairnBuffer.from(data, enc || "utf8"));
            else if (data instanceof Uint8Array) chunks.push(data);
            return this;
          },
          digest(enc) {
            const merged = CairnBuffer.concat(chunks);
            const hex = __bridge.hmac(normalizeHashAlgo(algo), keyHex, bytesToHex(merged));
            const out = CairnBuffer.from(hex, "hex");
            return enc ? out.toString(enc) : out;
          }
        };
      },
      randomBytes(size) {
        if (typeof __bridge.randomBytesHex === "function") {
          return CairnBuffer.from(__bridge.randomBytesHex(Number(size) || 0), "hex");
        }
        const n = Math.max(0, Number(size) || 0);
        const buf = new CairnBuffer(n);
        for (let i = 0; i < n; i++) buf[i] = Math.floor(Math.random() * 256);
        return buf;
      },
      createCipheriv(algo, key, iv) {
        const parts = String(algo || "aes-128-cbc").toLowerCase().split("-");
        const mode = (parts[parts.length - 1] || "cbc").toUpperCase();
        const keyHex = anyToHex(key);
        const ivHex = iv ? anyToHex(iv) : "";
        const chunks = [];
        let padding = "PKCS7";
        return {
          setAutoPadding(flag) { padding = flag === false ? "NoPadding" : "PKCS7"; return this; },
          update(data, inEnc, outEnc) {
            if (data !== undefined) {
              chunks.push(typeof data === "string" ? CairnBuffer.from(data, inEnc || "utf8") : CairnBuffer.from(data));
            }
            return outEnc ? "" : CairnBuffer.alloc(0);
          },
          final(outEnc) {
            const merged = CairnBuffer.concat(chunks);
            const hex = __bridge.aes(true, mode, padding, keyHex, ivHex, bytesToHex(merged));
            const out = CairnBuffer.from(hex, "hex");
            return outEnc ? out.toString(outEnc) : out;
          }
        };
      },
      createDecipheriv(algo, key, iv) {
        const parts = String(algo || "aes-128-cbc").toLowerCase().split("-");
        const mode = (parts[parts.length - 1] || "cbc").toUpperCase();
        const keyHex = anyToHex(key);
        const ivHex = iv ? anyToHex(iv) : "";
        const chunks = [];
        let padding = "PKCS7";
        return {
          setAutoPadding(flag) { padding = flag === false ? "NoPadding" : "PKCS7"; return this; },
          update(data, inEnc, outEnc) {
            if (data !== undefined) {
              chunks.push(typeof data === "string" ? CairnBuffer.from(data, inEnc || "utf8") : CairnBuffer.from(data));
            }
            return outEnc ? "" : CairnBuffer.alloc(0);
          },
          final(outEnc) {
            const merged = CairnBuffer.concat(chunks);
            const hex = __bridge.aes(false, mode, padding, keyHex, ivHex, bytesToHex(merged));
            const out = CairnBuffer.from(hex, "hex");
            return outEnc ? out.toString(outEnc) : out;
          }
        };
      },
      publicEncrypt(keySpec, buffer) {
        const keyStr = typeof keySpec === "string" ? keySpec : String((keySpec && keySpec.key) || "");
        const pad = keySpec && keySpec.padding === 3 ? "NoPadding" : "PKCS1Padding";
        const hex = __bridge.rsaEncryptHex(anyToHex(buffer), keyStr, pad);
        return CairnBuffer.from(hex, "hex");
      }
    };
  }

  // --- Lightweight WebDAV shim for MusicFree WebDAV plugins ---
  function createWebDavShim() {
    return {
      createClient(baseUrl, options = {}) {
        const cleanBase = String(baseUrl || "").replace(/\/+$/, "");
        const authHeader = options.username
          ? "Basic " + global.btoa(`${options.username}:${options.password || ""}`)
          : (options.token ? `Bearer ${options.token.access_token || options.token}` : undefined);
        const baseHeaders = Object.assign({}, options.headers || {});
        if (authHeader) baseHeaders["Authorization"] = authHeader;
        return {
          getFileDownloadLink(remotePath) {
            const rel = String(remotePath || "").replace(/^\/+/, "");
            return `${cleanBase}/${rel}`;
          },
          async getDirectoryContents(remotePath = "/") {
            const rel = String(remotePath || "/").replace(/^\/+/, "");
            const res = await axiosShim.request({
              url: `${cleanBase}/${rel}`,
              method: "PROPFIND",
              headers: Object.assign({ Depth: "1" }, baseHeaders)
            });
            return typeof res.data === "string" ? [] : (res.data || []);
          }
        };
      }
    };
  }

  // --- LX Music (洛雪自定义音源) `globalThis.lx` Runtime Compatibility Layer ---
  const lxState = {
    initedPayload: null,
    requestHandler: null,
    listeners: Object.create(null)
  };
  global.__cairnLx = lxState;

  const EVENT_NAMES = {
    inited: "inited",
    request: "request",
    updateAlert: "updateAlert"
  };

  function parseLxAesMode(rawMode) {
    const clean = String(rawMode || "aes-128-cbc").trim().toLowerCase();
    if (clean.includes("ecb")) return "ECB";
    if (clean.includes("ctr")) return "CTR";
    return "CBC";
  }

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
        lxState.initedPayload = data || {};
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

      const method = String(options.method || "GET").toUpperCase();
      const headers = normalizeHeadersMap(options.headers);
      let bodyData = options.body;
      if (bodyData === undefined && options.form !== undefined) {
        if (!findHeaderInsensitive(headers, "Content-Type")) {
          headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
        }
        bodyData = typeof options.form === "string"
          ? options.form
          : new CairnURLSearchParams(options.form).toString();
      }
      if (bodyData === undefined && options.formUrlEncoded !== undefined) {
        if (!findHeaderInsensitive(headers, "Content-Type")) {
          headers["Content-Type"] = "application/x-www-form-urlencoded;charset=utf-8";
        }
        bodyData = typeof options.formUrlEncoded === "string"
          ? options.formUrlEncoded
          : new CairnURLSearchParams(options.formUrlEncoded).toString();
      }
      const serializedBody = serializeBody(bodyData, headers);

      executeNativeHttp(String(url || ""), method, headers, serializedBody)
        .then((res) => {
          const rawText = typeof res.body === "string" ? res.body : "";
          let parsedBody = rawText;
          const trimmed = rawText.trim();
          if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try { parsedBody = JSON.parse(trimmed); } catch (_) { parsedBody = rawText; }
          }
          const resp = {
            statusCode: Number(res.status || 0),
            statusMessage: String(res.statusText || ""),
            headers: res.headers || {},
            body: parsedBody,
            raw: rawText
          };
          if (typeof callback === "function") callback(null, resp, parsedBody);
        })
        .catch((err) => {
          if (typeof callback === "function") callback(err, null, null);
        });

      return function cancelRequest() {};
    },
    utils: {
      buffer: {
        from(data, encoding) {
          return CairnBuffer.from(data, encoding);
        },
        bufToString(buf, format = "utf8") {
          if (buf instanceof CairnBuffer) return buf.toString(format);
          if (buf instanceof Uint8Array || Array.isArray(buf)) return CairnBuffer.from(buf).toString(format);
          return String(buf ?? "");
        }
      },
      crypto: {
        md5(str) {
          return __bridge.hash("MD5", anyToHex(str));
        },
        randomBytes(size) {
          if (typeof __bridge.randomBytesHex === "function") {
            return CairnBuffer.from(__bridge.randomBytesHex(Number(size) || 0), "hex");
          }
          const n = Math.max(0, Number(size) || 0);
          const buf = new CairnBuffer(n);
          for (let i = 0; i < n; i++) buf[i] = Math.floor(Math.random() * 256);
          return buf;
        },
        aesEncrypt(buffer, mode, key, iv) {
          const aesMode = parseLxAesMode(mode);
          const outHex = __bridge.aes(true, aesMode, "PKCS7", anyToHex(key), iv ? anyToHex(iv) : "", anyToHex(buffer));
          return CairnBuffer.from(outHex, "hex");
        },
        rsaEncrypt(buffer, key) {
          const outHex = __bridge.rsaEncryptHex(anyToHex(buffer), String(key || ""), "NoPadding");
          return CairnBuffer.from(outHex, "hex");
        }
      },
      zlib: {
        inflate(buffer) {
          if (typeof __bridge.zlibInflateHex !== "function") {
            return Promise.reject(new Error("zlib inflate not supported"));
          }
          const outHex = __bridge.zlibInflateHex(anyToHex(buffer));
          return Promise.resolve(CairnBuffer.from(outHex, "hex"));
        },
        deflate(buffer) {
          if (typeof __bridge.zlibDeflateHex !== "function") {
            return Promise.reject(new Error("zlib deflate not supported"));
          }
          const outHex = __bridge.zlibDeflateHex(anyToHex(buffer));
          return Promise.resolve(CairnBuffer.from(outHex, "hex"));
        }
      }
    }
  };

  global.Cairn = {
    http: global.http,
    crypto: cairnCrypto,
    env: global.env
  };

  // --- Lazy On-Demand CommonJS require() ---
  const moduleCache = Object.create(null);

  function loadAssetModule(assetKey) {
    if (moduleCache[assetKey]) return moduleCache[assetKey].exports;
    const code = __bridge.loadShim(assetKey);
    if (!code) {
      throw new Error("Module shim not found: " + assetKey);
    }
    const mod = { exports: {} };
    moduleCache[assetKey] = mod;
    const fn = __compile("exports", "require", "module", "__bridge", code);
    fn(mod.exports, global.require, mod, __bridge);
    attachDefaultExport(mod.exports);
    return mod.exports;
  }

  let cachedNodeCrypto = null;
  let cachedWebDav = null;

  global.require = function require(name) {
    const modName = String(name || "").trim().replace(/^node:/, "");
    if (modName === "axios") return axiosShim;
    if (modName === "buffer") return attachDefaultExport({ Buffer: global.Buffer });
    if (modName === "url") return attachDefaultExport({ URL: global.URL, URLSearchParams: global.URLSearchParams });
    if (modName === "qs" || modName === "querystring") return loadAssetModule("qs");
    if (modName === "he") return loadAssetModule("he");
    if (modName === "dayjs") return loadAssetModule("dayjs");
    if (modName === "cheerio") return loadAssetModule("cheerio");
    if (modName === "big-integer") return loadAssetModule("big-integer");
    if (modName === "crypto") {
      if (!cachedNodeCrypto) cachedNodeCrypto = attachDefaultExport(createNodeCryptoShim());
      return cachedNodeCrypto;
    }
    if (modName === "webdav") {
      if (!cachedWebDav) cachedWebDav = attachDefaultExport(createWebDavShim());
      return cachedWebDav;
    }
    if (modName === "events") {
      class EventEmitter {
        constructor() { this._ev = Object.create(null); }
        on(e, fn) { (this._ev[e] = this._ev[e] || []).push(fn); return this; }
        once(e, fn) {
          const w = (...a) => { this.off(e, w); fn(...a); };
          return this.on(e, w);
        }
        off(e, fn) {
          if (this._ev[e]) this._ev[e] = this._ev[e].filter((f) => f !== fn);
          return this;
        }
        emit(e, ...args) {
          for (const f of (this._ev[e] || []).slice()) f(...args);
          return true;
        }
      }
      return attachDefaultExport({ EventEmitter });
    }
    if (modName === "form-data") {
      return attachDefaultExport(class FormData {
        constructor() { this._parts = []; }
        append(k, v) { this._parts.push([String(k), String(v)]); }
        getHeaders() { return {}; }
      });
    }
    if (modName === "path") {
      return attachDefaultExport({
        join: (...p) => p.filter(Boolean).join("/").replace(/\/+/g, "/"),
        basename: (p) => String(p || "").split("/").pop() || "",
        extname: (p) => { const b = String(p || "").split("/").pop() || ""; const i = b.lastIndexOf("."); return i > 0 ? b.slice(i) : ""; }
      });
    }
    if (modName === "util") {
      return attachDefaultExport({
        promisify: (fn) => (...args) => new Promise((res, rej) => fn(...args, (e, v) => e ? rej(e) : res(v)))
      });
    }
    if (modName === "crypto-js" || modName.startsWith("crypto-js/")) {
      const cjs = loadAssetModule("crypto-js");
      if (modName === "crypto-js") return cjs;
      const sub = modName.slice("crypto-js/".length).toLowerCase();
      const subMap = {
        "md5": cjs.MD5,
        "sha1": cjs.SHA1,
        "sha256": cjs.SHA256,
        "sha512": cjs.SHA512,
        "hmac-md5": cjs.HmacMD5,
        "hmac-sha1": cjs.HmacSHA1,
        "hmac-sha256": cjs.HmacSHA256,
        "hmac-sha512": cjs.HmacSHA512,
        "aes": cjs.AES,
        "enc-utf8": cjs.enc.Utf8,
        "enc-hex": cjs.enc.Hex,
        "enc-base64": cjs.enc.Base64,
        "enc-latin1": cjs.enc.Latin1,
        "mode-cbc": cjs.mode.CBC,
        "mode-ecb": cjs.mode.ECB,
        "mode-ctr": cjs.mode.CTR,
        "pad-pkcs7": cjs.pad.Pkcs7,
        "pad-nopadding": cjs.pad.NoPadding,
        "pad-zeropadding": cjs.pad.ZeroPadding
      };
      if (subMap[sub] !== undefined) return subMap[sub];
      throw new Error("Unsupported crypto-js submodule: " + modName);
    }
    throw new Error("Module '" + modName + "' is not supported in Cairn JS sandbox");
  };

  // Disable eval inside plugin sandbox (guard against non-writable global descriptors)
  try {
    global.eval = function disabledEval() {
      throw new Error("eval is disabled in Cairn plugin sandbox");
    };
  } catch (_) {}
})(globalThis);
