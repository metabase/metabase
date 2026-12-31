const DEFAULT_SEPARATORS = ".,";
const DIGITS = /^\d+$/;
const INTEGER = /^[+-]?\d+$/;
const LEADING_GROUP = /^[+-]?\d{1,3}$/;
const GROUP = /^\d{3}$/;

const isInteger = ([leadingGroup, ...groups]: readonly string[]) =>
  groups.length > 0
    ? LEADING_GROUP.test(leadingGroup) &&
      groups.every((group) => GROUP.test(group))
    : INTEGER.test(leadingGroup);

/**
 * Rewrites a number formatted with `separators` (the decimal one, then the
 * thousands one, "," by default) as a plain one: "1.234,5" with ",." is
 * "1234.5". Returns any other text unchanged.
 */
export const normalizeNumber = (
  text: string,
  separators = DEFAULT_SEPARATORS,
) => {
  const [decimalSeparator, groupSeparator = ","] = separators;
  const [integer, ...fractions] = text
    .replace(/\s/g, " ")
    .split(decimalSeparator);
  const groups = integer.split(groupSeparator);
  const isNumber =
    isInteger(groups) &&
    fractions.length <= 1 &&
    fractions.every((fraction) => DIGITS.test(fraction));
  return isNumber ? [groups.join(""), ...fractions].join(".") : text;
};
