export const getNumberOr = <TValue, TReplacement>(
  value: TValue,
  replacement: TReplacement,
): number | TReplacement => {
  if (typeof value === "number") {
    return value;
  }

  if (typeof value === "string" && value.trim() !== "") {
    const number = Number(value);
    if (Number.isFinite(number)) {
      return number;
    }
  }

  return replacement;
};
