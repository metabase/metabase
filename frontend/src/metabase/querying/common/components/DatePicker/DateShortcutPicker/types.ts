import type {
  DatePickerOperator,
  DatePickerValueType,
} from "metabase/date-filters";

export interface TypeOption {
  label: string;
  type: DatePickerValueType;
  operators: DatePickerOperator[];
}
