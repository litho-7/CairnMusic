"use strict";

function pad(n, len = 2) {
  const s = String(Math.abs(n));
  return (n < 0 ? "-" : "") + s.padStart(len, "0");
}

function parseDate(input) {
  if (input === undefined || input === null) return new Date();
  if (input instanceof Dayjs) return new Date(input.$d.getTime());
  if (input instanceof Date) return new Date(input.getTime());
  if (typeof input === "number") return new Date(input);
  if (typeof input === "string") {
    const trimmed = input.trim();
    if (/^\d{10}$/.test(trimmed)) return new Date(Number(trimmed) * 1000);
    if (/^\d{13}$/.test(trimmed)) return new Date(Number(trimmed));
    // Normalize YYYY-MM-DD HH:mm:ss to ISO-like format for consistent JS parsing
    const normalized = trimmed.replace(/^(\d{4}-\d{2}-\d{2})\s+(\d{2}:\d{2})/, "$1T$2");
    return new Date(normalized);
  }
  return new Date(input);
}

function normalizeUnit(unit) {
  const u = String(unit || "").toLowerCase().replace(/s$/, "");
  if (u === "y") return "year";
  if (u === "m") return "month";
  if (u === "d") return "day";
  if (u === "w") return "week";
  if (u === "h") return "hour";
  if (u === "min") return "minute";
  if (u === "ms") return "millisecond";
  return u;
}

class Dayjs {
  constructor(input) {
    this.$d = parseDate(input);
  }

  isValid() {
    return !Number.isNaN(this.$d.getTime());
  }

  valueOf() {
    return this.$d.getTime();
  }

  unix() {
    return Math.floor(this.$d.getTime() / 1000);
  }

  toDate() {
    return new Date(this.$d.getTime());
  }

  toISOString() {
    return this.$d.toISOString();
  }

  clone() {
    return new Dayjs(this.$d.getTime());
  }

  year(v) {
    if (v === undefined) return this.$d.getFullYear();
    const d = this.toDate(); d.setFullYear(v); return new Dayjs(d);
  }
  month(v) {
    if (v === undefined) return this.$d.getMonth();
    const d = this.toDate(); d.setMonth(v); return new Dayjs(d);
  }
  date(v) {
    if (v === undefined) return this.$d.getDate();
    const d = this.toDate(); d.setDate(v); return new Dayjs(d);
  }
  day(v) {
    if (v === undefined) return this.$d.getDay();
    const d = this.toDate(); d.setDate(d.getDate() + (v - d.getDay())); return new Dayjs(d);
  }
  hour(v) {
    if (v === undefined) return this.$d.getHours();
    const d = this.toDate(); d.setHours(v); return new Dayjs(d);
  }
  minute(v) {
    if (v === undefined) return this.$d.getMinutes();
    const d = this.toDate(); d.setMinutes(v); return new Dayjs(d);
  }
  second(v) {
    if (v === undefined) return this.$d.getSeconds();
    const d = this.toDate(); d.setSeconds(v); return new Dayjs(d);
  }
  millisecond(v) {
    if (v === undefined) return this.$d.getMilliseconds();
    const d = this.toDate(); d.setMilliseconds(v); return new Dayjs(d);
  }

  add(num, unit) {
    const d = this.toDate();
    const n = Number(num);
    switch (normalizeUnit(unit)) {
      case "year": d.setFullYear(d.getFullYear() + n); break;
      case "month": d.setMonth(d.getMonth() + n); break;
      case "week": d.setDate(d.getDate() + n * 7); break;
      case "day": case "date": d.setDate(d.getDate() + n); break;
      case "hour": d.setHours(d.getHours() + n); break;
      case "minute": d.setMinutes(d.getMinutes() + n); break;
      case "second": d.setSeconds(d.getSeconds() + n); break;
      case "millisecond": d.setMilliseconds(d.getMilliseconds() + n); break;
      default: break;
    }
    return new Dayjs(d);
  }

  subtract(num, unit) {
    return this.add(-Number(num), unit);
  }

  startOf(unit) {
    const d = this.toDate();
    switch (normalizeUnit(unit)) {
      case "year": d.setMonth(0, 1); d.setHours(0, 0, 0, 0); break;
      case "month": d.setDate(1); d.setHours(0, 0, 0, 0); break;
      case "week": d.setDate(d.getDate() - d.getDay()); d.setHours(0, 0, 0, 0); break;
      case "day": case "date": d.setHours(0, 0, 0, 0); break;
      case "hour": d.setMinutes(0, 0, 0); break;
      case "minute": d.setSeconds(0, 0); break;
      case "second": d.setMilliseconds(0); break;
      default: break;
    }
    return new Dayjs(d);
  }

  endOf(unit) {
    const d = this.toDate();
    switch (normalizeUnit(unit)) {
      case "year": d.setMonth(11, 31); d.setHours(23, 59, 59, 999); break;
      case "month": d.setMonth(d.getMonth() + 1, 0); d.setHours(23, 59, 59, 999); break;
      case "week": d.setDate(d.getDate() + (6 - d.getDay())); d.setHours(23, 59, 59, 999); break;
      case "day": case "date": d.setHours(23, 59, 59, 999); break;
      case "hour": d.setMinutes(59, 59, 999); break;
      case "minute": d.setSeconds(59, 999); break;
      case "second": d.setMilliseconds(999); break;
      default: break;
    }
    return new Dayjs(d);
  }

  diff(other, unit = "millisecond", float = false) {
    const that = dayjs(other);
    const ms = this.valueOf() - that.valueOf();
    let res;
    switch (normalizeUnit(unit)) {
      case "year": res = ms / (365 * 86400000); break;
      case "month": res = ms / (30 * 86400000); break;
      case "week": res = ms / (7 * 86400000); break;
      case "day": case "date": res = ms / 86400000; break;
      case "hour": res = ms / 3600000; break;
      case "minute": res = ms / 60000; break;
      case "second": res = ms / 1000; break;
      default: res = ms; break;
    }
    return float ? res : Math.trunc(res);
  }

  isBefore(other, unit) {
    const o = dayjs(other);
    return unit ? this.endOf(unit).valueOf() < o.startOf(unit).valueOf() : this.valueOf() < o.valueOf();
  }

  isAfter(other, unit) {
    const o = dayjs(other);
    return unit ? this.startOf(unit).valueOf() > o.endOf(unit).valueOf() : this.valueOf() > o.valueOf();
  }

  isSame(other, unit) {
    const o = dayjs(other);
    if (!unit) return this.valueOf() === o.valueOf();
    return this.startOf(unit).valueOf() <= o.valueOf() && o.valueOf() <= this.endOf(unit).valueOf();
  }

  format(fmt = "YYYY-MM-DDTHH:mm:ssZ") {
    if (!this.isValid()) return "Invalid Date";
    const d = this.$d;
    const Y = d.getFullYear();
    const M = d.getMonth() + 1;
    const D = d.getDate();
    const W = d.getDay();
    const H = d.getHours();
    const h = H % 12 || 12;
    const m = d.getMinutes();
    const s = d.getSeconds();
    const ms = d.getMilliseconds();
    const tzMin = -d.getTimezoneOffset();
    const tzSign = tzMin >= 0 ? "+" : "-";
    const tzH = pad(Math.floor(Math.abs(tzMin) / 60));
    const tzM = pad(Math.abs(tzMin) % 60);

    const tokens = {
      YYYY: String(Y),
      YY: String(Y).slice(-2),
      MM: pad(M),
      M: String(M),
      DD: pad(D),
      D: String(D),
      d: String(W),
      HH: pad(H),
      H: String(H),
      hh: pad(h),
      h: String(h),
      mm: pad(m),
      m: String(m),
      ss: pad(s),
      s: String(s),
      SSS: pad(ms, 3),
      A: H < 12 ? "AM" : "PM",
      a: H < 12 ? "am" : "pm",
      ZZ: `${tzSign}${tzH}${tzM}`,
      Z: `${tzSign}${tzH}:${tzM}`
    };

    return String(fmt).replace(
      /\[([^\]]+)]|YYYY|YY|MM|M|DD|D|d|HH|H|hh|h|mm|m|ss|s|SSS|A|a|ZZ|Z/g,
      (match, escaped) => (escaped !== undefined ? escaped : tokens[match])
    );
  }
}

function dayjs(input) {
  if (input instanceof Dayjs) return input.clone();
  return new Dayjs(input);
}

dayjs.unix = (sec) => new Dayjs(Number(sec) * 1000);
dayjs.isDayjs = (v) => v instanceof Dayjs;
dayjs.extend = (plugin, option) => {
  if (typeof plugin === "function") plugin(option, Dayjs, dayjs);
  return dayjs;
};

module.exports = dayjs;
