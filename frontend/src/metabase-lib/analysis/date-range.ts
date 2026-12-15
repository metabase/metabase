import {
  type DatePickerValue,
  deserializeDateParameterValue,
} from "metabase/date-filters";

/**
 * The date picker value of an analysis's `date_range`. `undefined` for anything
 * the date picker can't produce, including months and quarters.
 */
export function parseDateRange(dateRange: string): DatePickerValue | undefined {
  const value = deserializeDateParameterValue(dateRange);
  return value === null || value.type === "month" || value.type === "quarter"
    ? undefined
    : value;
}
