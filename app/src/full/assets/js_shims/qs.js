"use strict";

function encodeVal(str, shouldEncode) {
  return shouldEncode ? encodeURIComponent(String(str)) : String(str);
}

function stringifyPair(prefix, value, opts) {
  const { encode, arrayFormat, skipNulls, allowDots } = opts;
  if (value === undefined) return [];
  if (value === null) {
    if (skipNulls) return [];
    return [encodeVal(prefix, encode) + "="];
  }
  if (Array.isArray(value)) {
    if (arrayFormat === "comma") {
      if (value.length === 0) return [];
      const joined = value.map((v) => encodeVal(v == null ? "" : v, encode)).join(",");
      return [encodeVal(prefix, encode) + "=" + joined];
    }
    const out = [];
    for (let i = 0; i < value.length; i++) {
      const item = value[i];
      if (item === undefined) continue;
      let key;
      if (arrayFormat === "brackets") key = `${prefix}[]`;
      else if (arrayFormat === "repeat") key = prefix;
      else key = `${prefix}[${i}]`;
      out.push(...stringifyPair(key, item, opts));
    }
    return out;
  }
  if (typeof value === "object") {
    const out = [];
    for (const k of Object.keys(value)) {
      const nextKey = allowDots ? `${prefix}.${k}` : `${prefix}[${k}]`;
      out.push(...stringifyPair(nextKey, value[k], opts));
    }
    return out;
  }
  return [encodeVal(prefix, encode) + "=" + encodeVal(value, encode)];
}

function stringify(obj, options = {}) {
  if (!obj || typeof obj !== "object") return "";
  const opts = {
    encode: options.encode !== false,
    delimiter: options.delimiter || "&",
    arrayFormat: options.arrayFormat || "indices",
    skipNulls: Boolean(options.skipNulls),
    allowDots: Boolean(options.allowDots),
    addQueryPrefix: Boolean(options.addQueryPrefix)
  };
  const keys = options.sort ? Object.keys(obj).sort(typeof options.sort === "function" ? options.sort : undefined) : Object.keys(obj);
  const parts = [];
  for (const k of keys) {
    parts.push(...stringifyPair(k, obj[k], opts));
  }
  const res = parts.join(opts.delimiter);
  if (!res) return "";
  return opts.addQueryPrefix ? "?" + res : res;
}

function setNested(target, path, val) {
  let curr = target;
  for (let i = 0; i < path.length - 1; i++) {
    const key = path[i];
    const nextKey = path[i + 1];
    const isNextIndex = nextKey === "" || /^\d+$/.test(nextKey);
    if (curr[key] === undefined || typeof curr[key] !== "object") {
      curr[key] = isNextIndex ? [] : {};
    }
    curr = curr[key];
  }
  const leaf = path[path.length - 1];
  if (Array.isArray(curr) && leaf === "") {
    curr.push(val);
  } else if (curr[leaf] !== undefined) {
    curr[leaf] = Array.isArray(curr[leaf]) ? curr[leaf].concat(val) : [curr[leaf], val];
  } else {
    curr[leaf] = val;
  }
}

function parse(str, options = {}) {
  const result = {};
  if (typeof str !== "string" || !str) return result;
  const clean = options.ignoreQueryPrefix && str.startsWith("?") ? str.slice(1) : str;
  const delimiter = options.delimiter || "&";
  const parts = clean.split(delimiter);
  for (const part of parts) {
    if (!part) continue;
    const eqIdx = part.indexOf("=");
    const rawKey = eqIdx >= 0 ? part.slice(0, eqIdx) : part;
    const rawVal = eqIdx >= 0 ? part.slice(eqIdx + 1) : "";
    const key = decodeURIComponent(rawKey.replace(/\+/g, " "));
    const val = decodeURIComponent(rawVal.replace(/\+/g, " "));

    const bracketIdx = key.indexOf("[");
    if (bracketIdx < 0) {
      if (result[key] !== undefined) {
        result[key] = Array.isArray(result[key]) ? result[key].concat(val) : [result[key], val];
      } else {
        result[key] = val;
      }
    } else {
      const root = key.slice(0, bracketIdx);
      const rest = key.slice(bracketIdx);
      const segments = [root];
      const reg = /\[([^\]]*)\]/g;
      let m;
      while ((m = reg.exec(rest)) !== null) {
        segments.push(m[1]);
      }
      setNested(result, segments, val);
    }
  }
  return result;
}

module.exports = { stringify, parse };
