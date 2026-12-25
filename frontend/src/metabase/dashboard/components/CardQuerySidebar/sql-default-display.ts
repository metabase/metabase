import { getSensibleDisplays } from "metabase/viz-core";
import { isDate, isNumeric, isString } from "metabase-lib/v1/types/utils/isa";
import type { Card, CardDisplayType, Dataset } from "metabase-types/api";

/**
 * PROTOTYPE: the chart that a SQL result starts as, from the shape of what the query returned:
 * a single value is a number, a date with numbers is a line, a text column with numbers is a
 * bar, and anything else stays a table. The app has no such rule for SQL: there, a SQL
 * question starts as a table.
 */
export function getDefaultSqlDisplay(
  card: Card,
  result: Dataset,
): CardDisplayType {
  const { cols, rows } = result.data;
  if (cols.length === 1 && rows.length === 1) {
    return "scalar";
  }
  const [first, ...others] = cols;
  const hasValues = others.length > 0 && others.some((col) => isNumeric(col));
  const guess: CardDisplayType =
    hasValues && isDate(first)
      ? "line"
      : hasValues && isString(first)
        ? "bar"
        : "table";
  // the chart's own check has the last word
  const isSensible = getSensibleDisplays([
    { card: { ...card, display: guess }, data: result.data },
  ]).includes(guess);
  return isSensible ? guess : "table";
}
