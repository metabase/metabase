import { useMemo } from "react";
import { match } from "ts-pattern";

import { ExcludeDatePicker } from "metabase/querying/common/components/DatePicker/ExcludeDatePicker";
import { RelativeDatePicker } from "metabase/querying/common/components/DatePicker/RelativeDatePicker";
import { SpecificDatePicker } from "metabase/querying/common/components/DatePicker/SpecificDatePicker";
import {
  DATE_PICKER_DIRECTIONS,
  DATE_PICKER_OPERATORS,
} from "metabase/querying/common/constants";
import type { DatePickerValueType } from "metabase/querying/common/types";
import { getDatePickerUnits } from "metabase/querying/filters/utils/dates";
import type * as Lib from "metabase-lib";

type DateValuePickerProps = {
  query: Lib.Query;
  stageIndex: number;
  column: Lib.ColumnMetadata;
  type: DatePickerValueType;
};

// TODO: picking a value doesn't change the draft yet, and the back button doesn't return to the operator list
const handleChange = () => {};
const handleBack = () => {};

export const DateValuePicker = ({
  query,
  stageIndex,
  column,
  type,
}: DateValuePickerProps) => {
  const availableUnits = useMemo(
    () => getDatePickerUnits(query, stageIndex, column),
    [query, stageIndex, column],
  );

  return match(type)
    .with("specific", () => (
      <SpecificDatePicker
        availableOperators={DATE_PICKER_OPERATORS}
        availableUnits={availableUnits}
        onChange={handleChange}
        onBack={handleBack}
      />
    ))
    .with("relative", () => (
      <RelativeDatePicker
        value={undefined}
        availableUnits={availableUnits}
        availableDirections={DATE_PICKER_DIRECTIONS}
        onChange={handleChange}
        onBack={handleBack}
      />
    ))
    .with("exclude", () => (
      <ExcludeDatePicker
        availableOperators={DATE_PICKER_OPERATORS}
        availableUnits={availableUnits}
        onChange={handleChange}
        onBack={handleBack}
      />
    ))
    .exhaustive();
};
