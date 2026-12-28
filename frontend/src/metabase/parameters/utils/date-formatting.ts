import {
  deserializeDateParameterValue,
  getDateFilterDisplayName,
} from "metabase/date-filters";
import type {
  DateFormattingSettings,
  Parameter,
  ParameterValueOrArray,
} from "metabase-types/api";

export function formatDateValue(
  parameter: Parameter,
  value: ParameterValueOrArray | null | undefined,
  formattingSettings?: DateFormattingSettings,
): string | null {
  const filter = deserializeDateParameterValue(value);
  if (filter == null) {
    return null;
  }

  return getDateFilterDisplayName(filter, {
    withPrefix: parameter.type !== "date/single",
    formattingSettings,
  });
}
