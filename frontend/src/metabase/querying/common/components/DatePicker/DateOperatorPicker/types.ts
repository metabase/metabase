import type {
  DatePickerOperator,
  RelativeIntervalDirection,
} from "metabase/date-filters";

export type OptionType =
  | "none"
  | DatePickerOperator
  | RelativeIntervalDirection;

export interface OperatorOption {
  label: string;
  value: OptionType;
  operators: DatePickerOperator[];
}
