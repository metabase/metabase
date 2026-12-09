import { useMemo } from "react";
import { match } from "ts-pattern";

import { ExcludeDatePicker } from "metabase/querying/common/components/DatePicker/ExcludeDatePicker";
import { RelativeDatePicker } from "metabase/querying/common/components/DatePicker/RelativeDatePicker";
import { SpecificDatePicker } from "metabase/querying/common/components/DatePicker/SpecificDatePicker";
import {
  DATE_PICKER_DIRECTIONS,
  DATE_PICKER_OPERATORS,
} from "metabase/querying/common/constants";
import type {
  DatePickerValue,
  DatePickerValueType,
} from "metabase/querying/common/types";
import {
  getDatePickerUnits,
  isDatePickerValue,
} from "metabase/querying/filters/utils/dates";
import type * as Lib from "metabase-lib";

type DateValuePickerProps = {
  query: Lib.Query;
  stageIndex: number;
  column: Lib.ColumnMetadata;
  type: DatePickerValueType;
  /** possibly incompatible value (kept after operator change) */
  value: unknown;
  onChange: (value: DatePickerValue) => void;
};

// TODO: the back button doesn't return to the operator list yet
const handleBack = () => {};

export const DateValuePicker = ({
  query,
  stageIndex,
  column,
  type,
  value: anyValue,
  onChange,
}: DateValuePickerProps) => {
  const availableUnits = useMemo(
    () => getDatePickerUnits(query, stageIndex, column),
    [query, stageIndex, column],
  );
  const value = isDatePickerValue(anyValue) ? anyValue : undefined;

  return match(type)
    .with("specific", () => (
      <SpecificDatePicker
        value={value?.type === "specific" ? value : undefined}
        availableOperators={DATE_PICKER_OPERATORS}
        availableUnits={availableUnits}
        onChange={onChange}
        onBack={handleBack}
      />
    ))
    .with("relative", () => (
      <RelativeDatePicker
        value={value?.type === "relative" ? value : undefined}
        availableUnits={availableUnits}
        availableDirections={DATE_PICKER_DIRECTIONS}
        onChange={onChange}
        onBack={handleBack}
      />
    ))
    .with("exclude", () => (
      <ExcludeDatePicker
        value={value?.type === "exclude" ? value : undefined}
        availableOperators={DATE_PICKER_OPERATORS}
        availableUnits={availableUnits}
        onChange={onChange}
        onBack={handleBack}
      />
    ))
    .exhaustive();
};
