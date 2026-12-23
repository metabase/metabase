const STRICT_DECIMAL_REGEX = /^-?\d+\.\d+$/;

export type DecimalString = `${number}.${number}`;

export const isDecimalString = (value: unknown): value is DecimalString => {
  return typeof value === "string" && STRICT_DECIMAL_REGEX.test(value);
};

export const isObject = (
  value: unknown,
): value is Record<string | number | symbol, unknown> => {
  return typeof value === "object" && value !== null;
};

export const isRecord = (value: unknown): value is Record<string, unknown> =>
  isObject(value) && !Array.isArray(value);

export const isFunction = (
  value: unknown,
): value is (...args: unknown[]) => unknown => {
  return typeof value === "function";
};

export const isMap = (value: unknown): value is Map<unknown, unknown> => {
  return Object.prototype.toString.call(value) === "[object Map]";
};

export const isSet = (value: unknown): value is Set<unknown> => {
  return Object.prototype.toString.call(value) === "[object Set]";
};

export const isDate = (value: unknown): value is Date => {
  return Object.prototype.toString.call(value) === "[object Date]";
};
