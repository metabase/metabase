export const isObject = (
  value: unknown,
): value is Record<string | number | symbol, unknown> => {
  return typeof value === "object" && value !== null;
};

/** Whether a value is an object that isn't an array, like a parsed JSON object. */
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

export const isOneOf = <T>(values: readonly T[], value: unknown): value is T =>
  values.some((item) => item === value);

export const isDate = (value: unknown): value is Date => {
  return Object.prototype.toString.call(value) === "[object Date]";
};
