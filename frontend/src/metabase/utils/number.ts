/* eslint-disable @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import { type DecimalString, isDecimalString } from "metabase-types/guards";

const INTEGER_REGEX = /^[+-]?\d+$/;
const DECIMAL_REGEX = /^[+-]?(?:\d+\.\d*|\.\d+)$/;

export type { DecimalString };
export type NumberValue = number | bigint | DecimalString;

interface DecimalParts {
  negative: boolean;
  intPart: string;
  fracPart: string;
}

function splitDecimalParts(raw: string): DecimalParts {
  let s = raw.trim();
  const negative = s.startsWith("-");
  if (s.startsWith("-") || s.startsWith("+")) {
    s = s.slice(1);
  }
  const [rawInt = "", rawFrac = ""] = s.split(".");
  const intPart = rawInt.replace(/^0+/, "") || "0";
  const fracPart = rawFrac.replace(/0+$/, "");
  const isZero = intPart === "0" && fracPart === "";
  return {
    negative: isZero ? false : negative,
    intPart,
    fracPart,
  };
}

function normalizeDecimalString(raw: string): string {
  const { negative, intPart, fracPart } = splitDecimalParts(raw);
  return `${negative ? "-" : ""}${intPart}${fracPart ? `.${fracPart}` : ""}`;
}

function floatToDecimalString(value: number): string {
  if (Object.is(value, -0) || value === 0) {
    return "0";
  }
  const str = String(value);
  const expIndex = str.search(/[eE]/);
  if (expIndex === -1) {
    return normalizeDecimalString(str);
  }

  const negative = str.startsWith("-");
  const mantissa = str.slice(negative ? 1 : 0, expIndex);
  const exponent = parseInt(str.slice(expIndex + 1), 10);
  const [intPart = "", fracPart = ""] = mantissa.split(".");
  const digits = intPart + fracPart;
  const decimalPos = intPart.length + exponent;

  let expanded: string;
  if (decimalPos <= 0) {
    expanded = `0.${"0".repeat(-decimalPos)}${digits}`;
  } else if (decimalPos >= digits.length) {
    expanded = `${digits}${"0".repeat(decimalPos - digits.length)}`;
  } else {
    expanded = `${digits.slice(0, decimalPos)}.${digits.slice(decimalPos)}`;
  }

  return normalizeDecimalString(negative ? `-${expanded}` : expanded);
}

function formatPreservedDecimal(trimmed: string): string {
  let s = trimmed;
  const negative = s.startsWith("-");
  if (s.startsWith("-") || s.startsWith("+")) {
    s = s.slice(1);
  }
  const [rawInt = "", rawFrac = ""] = s.split(".");
  const intPart = rawInt.replace(/^0+/, "") || "0";
  const isZero = intPart === "0" && /^0*$/.test(rawFrac);
  const sign = negative && !isZero ? "-" : "";
  return rawFrac ? `${sign}${intPart}.${rawFrac}` : `${sign}${intPart}`;
}

function toDecimalParts(value: NumberValue): DecimalParts {
  if (typeof value === "number") {
    return splitDecimalParts(floatToDecimalString(value));
  }
  if (typeof value === "bigint") {
    return splitDecimalParts(String(value));
  }
  return splitDecimalParts(value);
}

export function compareNumberValues(
  a: NumberValue,
  b: NumberValue,
): -1 | 0 | 1 {
  if (typeof a === "number" && typeof b === "number") {
    return a < b ? -1 : a > b ? 1 : 0;
  }
  if (typeof a === "bigint" && typeof b === "bigint") {
    return a < b ? -1 : a > b ? 1 : 0;
  }
  if (typeof a === "number" && !Number.isFinite(a)) {
    return a > 0 ? 1 : a < 0 ? -1 : 0;
  }
  if (typeof b === "number" && !Number.isFinite(b)) {
    return b > 0 ? -1 : b < 0 ? 1 : 0;
  }

  const pa = toDecimalParts(a);
  const pb = toDecimalParts(b);

  if (pa.negative !== pb.negative) {
    return pa.negative ? -1 : 1;
  }

  let magCmp: -1 | 0 | 1 = 0;
  if (pa.intPart.length !== pb.intPart.length) {
    magCmp = pa.intPart.length < pb.intPart.length ? -1 : 1;
  } else if (pa.intPart !== pb.intPart) {
    magCmp = pa.intPart < pb.intPart ? -1 : 1;
  } else if (pa.fracPart !== pb.fracPart) {
    magCmp = pa.fracPart < pb.fracPart ? -1 : 1;
  }

  if (magCmp === 0) {
    return 0;
  }
  return pa.negative ? (magCmp === -1 ? 1 : -1) : magCmp;
}

export function multiplyDecimalString(
  a: DecimalString,
  b: number,
): NumberValue {
  if (!Number.isFinite(b) || b === 0) {
    return 0;
  }
  const pa = splitDecimalParts(a);
  if (pa.intPart === "0" && pa.fracPart === "") {
    return 0;
  }
  const pb = splitDecimalParts(floatToDecimalString(b));
  const negative = pa.negative !== pb.negative;
  const totalScale = pa.fracPart.length + pb.fracPart.length;
  const product =
    BigInt(pa.intPart + pa.fracPart) * BigInt(pb.intPart + pb.fracPart);
  const digits = String(product);

  let result: string;
  if (totalScale === 0) {
    result = digits;
  } else if (digits.length <= totalScale) {
    result = `0.${"0".repeat(totalScale - digits.length)}${digits}`;
  } else {
    const splitAt = digits.length - totalScale;
    result = `${digits.slice(0, splitAt)}.${digits.slice(splitAt)}`;
  }

  const normalized = normalizeDecimalString(negative ? `-${result}` : result);
  return parseNumber(normalized) ?? 0;
}

export function parseNumber(value: string): NumberValue | null {
  // TODO(eric, 2025-12-23): we should check if the string is a valid number
  // if value === "1j", this function returns 1
  // I tried it and it broke a number of tests
  // Example:
  //   if (!Number.isFinite(Number(value))) {
  //     return null;
  //    }

  const trimmed = value.trim();

  if (INTEGER_REGEX.test(trimmed)) {
    const number = parseFloat(trimmed);
    if (Number.isSafeInteger(number)) {
      return number;
    }
    return BigInt(trimmed);
  }

  if (DECIMAL_REGEX.test(trimmed)) {
    if (trimmed.endsWith(".")) {
      return parseNumber(trimmed.slice(0, -1));
    }
    const number = parseFloat(trimmed);
    if (
      Number.isFinite(number) &&
      normalizeDecimalString(trimmed) === floatToDecimalString(number)
    ) {
      return number;
    }
    const preserved = formatPreservedDecimal(trimmed);
    return isDecimalString(preserved) ? preserved : number;
  }

  const number = parseFloat(value);
  if (!Number.isFinite(number)) {
    return null;
  }

  return number;
}

/**
 * @deprecated: use parseNumber to avoid precision loss
 */
export function parseNumberValue(value: any): number | null {
  const number = Number.parseFloat(value);

  if (Number.isFinite(number)) {
    return number;
  } else {
    return null;
  }
}
