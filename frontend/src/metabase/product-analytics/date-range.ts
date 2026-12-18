import type { DatePickerValue } from "metabase/querying/common/types";
import { getDateFilterClause } from "metabase/querying/filters/utils/dates";
import { deserializeDateParameterValue } from "metabase/querying/parameters/utils/parsing";
import type * as Lib from "metabase-lib";

/**
 * The date picker value of a date range stored in the format dashboard date
 * filters use, like "past90days". `undefined` for anything the date picker
 * can't produce, including months and quarters.
 */
export const parseDateRange = (value: unknown): DatePickerValue | undefined => {
  if (typeof value !== "string") {
    return undefined;
  }
  const parsed = deserializeDateParameterValue(value);
  if (parsed === null || parsed.type === "month" || parsed.type === "quarter") {
    return undefined;
  }
  return parsed;
};

// A stopgap until the planner can parse date strings in cljc: the server
// builds the same filter when it compiles a saved analysis
// (`date-range-filter` in `metabase.queries-rest.api.card`), so keep the
// two in sync.
export function getDateRangeFilter(
  column: Lib.ColumnMetadata,
  dateRange: string,
): Lib.ExpressionClause {
  const value = parseDateRange(dateRange);
  if (value === undefined) {
    throw new Error(`Invalid date range ${dateRange}`);
  }
  return getDateFilterClause(column, value);
}
