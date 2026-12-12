"use strict";

// Lightweight `big-integer` compatible shim backed by QuickJS native BigInt
function toBigInt(val, radix) {
  if (val instanceof BigIntWrapper) return val._v;
  if (typeof val === "bigint") return val;
  if (typeof val === "number") return BigInt(Math.trunc(val));
  const str = String(val ?? "0").trim();
  if (!str) return 0n;
  if (!radix || radix === 10) return BigInt(str);
  const neg = str.startsWith("-");
  const digits = neg ? str.slice(1) : str;
  const base = BigInt(radix);
  let acc = 0n;
  for (let i = 0; i < digits.length; i++) {
    const ch = digits[i].toLowerCase();
    const code = ch.charCodeAt(0);
    const d = code >= 97 ? code - 87 : code - 48;
    if (d < 0 || d >= radix) throw new RangeError("Invalid digit in radix " + radix);
    acc = acc * base + BigInt(d);
  }
  return neg ? -acc : acc;
}

function modPowBigInt(base, exp, mod) {
  if (mod === 1n) return 0n;
  let result = 1n;
  let b = ((base % mod) + mod) % mod;
  let e = exp;
  while (e > 0n) {
    if (e & 1n) result = (result * b) % mod;
    e >>= 1n;
    b = (b * b) % mod;
  }
  return result;
}

class BigIntWrapper {
  constructor(v, radix) {
    this._v = toBigInt(v, radix);
  }
  add(n) { return new BigIntWrapper(this._v + toBigInt(n)); }
  plus(n) { return this.add(n); }
  subtract(n) { return new BigIntWrapper(this._v - toBigInt(n)); }
  minus(n) { return this.subtract(n); }
  multiply(n) { return new BigIntWrapper(this._v * toBigInt(n)); }
  times(n) { return this.multiply(n); }
  divide(n) { return new BigIntWrapper(this._v / toBigInt(n)); }
  over(n) { return this.divide(n); }
  mod(n) { return new BigIntWrapper(this._v % toBigInt(n)); }
  remainder(n) { return this.mod(n); }
  pow(n) { return new BigIntWrapper(this._v ** toBigInt(n)); }
  modPow(exp, mod) { return new BigIntWrapper(modPowBigInt(this._v, toBigInt(exp), toBigInt(mod))); }
  shiftLeft(n) { return new BigIntWrapper(this._v << toBigInt(n)); }
  shiftRight(n) { return new BigIntWrapper(this._v >> toBigInt(n)); }
  and(n) { return new BigIntWrapper(this._v & toBigInt(n)); }
  or(n) { return new BigIntWrapper(this._v | toBigInt(n)); }
  xor(n) { return new BigIntWrapper(this._v ^ toBigInt(n)); }
  not() { return new BigIntWrapper(~this._v); }
  abs() { return new BigIntWrapper(this._v < 0n ? -this._v : this._v); }
  negate() { return new BigIntWrapper(-this._v); }
  compare(n) {
    const o = toBigInt(n);
    return this._v < o ? -1 : this._v > o ? 1 : 0;
  }
  compareTo(n) { return this.compare(n); }
  equals(n) { return this._v === toBigInt(n); }
  eq(n) { return this.equals(n); }
  neq(n) { return !this.equals(n); }
  greater(n) { return this._v > toBigInt(n); }
  gt(n) { return this.greater(n); }
  greaterOrEquals(n) { return this._v >= toBigInt(n); }
  geq(n) { return this.greaterOrEquals(n); }
  lesser(n) { return this._v < toBigInt(n); }
  lt(n) { return this.lesser(n); }
  lesserOrEquals(n) { return this._v <= toBigInt(n); }
  leq(n) { return this.lesserOrEquals(n); }
  isZero() { return this._v === 0n; }
  isNegative() { return this._v < 0n; }
  isPositive() { return this._v > 0n; }
  isEven() { return (this._v & 1n) === 0n; }
  isOdd() { return (this._v & 1n) === 1n; }
  toJSNumber() { return Number(this._v); }
  valueOf() { return Number(this._v); }
  toString(radix = 10) { return this._v.toString(radix); }
  toJSON() { return this._v.toString(10); }
}

function bigInt(value, radix) {
  if (value === undefined) return new BigIntWrapper(0n);
  return new BigIntWrapper(value, radix);
}

bigInt.zero = new BigIntWrapper(0n);
bigInt.one = new BigIntWrapper(1n);
bigInt.minusOne = new BigIntWrapper(-1n);
bigInt.isInstance = (x) => x instanceof BigIntWrapper;
bigInt.fromArray = function (digits, base = 10, isNegative = false) {
  const b = BigInt(base);
  let acc = 0n;
  for (const d of digits) acc = acc * b + BigInt(d);
  return new BigIntWrapper(isNegative ? -acc : acc);
};
bigInt.default = bigInt;

module.exports = bigInt;
