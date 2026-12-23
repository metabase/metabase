import { BADGE_CATEGORY_COLORS, type BadgeCategoryColor } from "./constants";

/**
 * Gives each distinct value in a list its own category color. The same set of
 * values always gets the same colors, whatever their order. Colors repeat only
 * once every category color is used.
 */
export function getBadgeCategoryColors(
  values: Iterable<string>,
): Map<string, BadgeCategoryColor> {
  const distinctValues = [...new Set(values)].sort();
  return new Map(
    distinctValues.map((value, index) => [
      value,
      BADGE_CATEGORY_COLORS[index % BADGE_CATEGORY_COLORS.length],
    ]),
  );
}
