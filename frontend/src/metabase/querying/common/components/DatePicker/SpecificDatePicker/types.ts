import type { SpecificDatePickerOperator } from "metabase/date-filters";

export interface Tab {
  label: string;
  operator: SpecificDatePickerOperator;
}
