import { match } from "ts-pattern";

import type { ValuePickerProps } from "metabase/filter-bar";
import type { DatePickerValueType } from "metabase/querying/common/types";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { FieldId } from "metabase-types/api";

import {
  canListFieldValues,
  canRemapFieldValues,
  canSearchFieldValues,
} from "../../FilterPicker/FilterValuePicker/utils";
import { getDatePickerType } from "../dates";
import { replaceStageFilters } from "../trees-to-query";

import { DateValuePicker } from "./DateValuePicker";
import { FieldValuesList } from "./FieldValuesList";
import { NumberValuePicker } from "./NumberValuePicker";

type ValuePickerType =
  | {
      type: "field-values";
      fieldId: FieldId;
      searchFieldId: FieldId | null;
      canListValues: boolean;
      canSearchValues: boolean;
    }
  | {
      type: "date";
      column: Lib.ColumnMetadata;
      pickerType: DatePickerValueType;
    }
  | { type: "number"; column: Lib.ColumnMetadata };

const LIST_OPERATORS = ["=", "!="];
const SLIDER_OPERATORS = ["between", "=", "!=", ">", ">=", "<", "<="];

const canShowSlider = (column: Lib.ColumnMetadata, operator: string) =>
  SLIDER_OPERATORS.includes(operator) &&
  Lib.isNumeric(column) &&
  !Lib.isID(column) &&
  !Lib.isCategory(column) &&
  !Lib.isCoordinate(column);

const canShowFieldValues = (
  operator: string,
  text: string,
  canListValues: boolean,
  canSearchValues: boolean,
) =>
  LIST_OPERATORS.includes(operator) &&
  (canListValues || canSearchValues || text.trim() !== "");

const getValuePickerType = (
  query: Lib.Query,
  { parts, query: text }: ValuePickerProps<Lib.FilterClause>,
): ValuePickerType | null => {
  const {
    column: { value: column },
    operator,
  } = parts;

  if (!Lib.isColumnMetadata(column)) {
    return null;
  }
  if (Lib.isDateOrDateTime(column)) {
    const pickerType = getDatePickerType(operator.operator);
    return pickerType ? { type: "date", column, pickerType } : null;
  }
  if (Lib.isTemporal(column)) {
    return null;
  }

  const fieldInfo = Lib.fieldSearchInfo(query, column);
  const { fieldId, searchFieldId } = fieldInfo;
  if (
    !canRemapFieldValues(fieldInfo) &&
    canShowSlider(column, operator.operator)
  ) {
    return { type: "number", column };
  }

  const canListValues = canListFieldValues(fieldInfo);
  const canSearchValues = canSearchFieldValues(fieldInfo);
  if (
    fieldId != null &&
    canShowFieldValues(operator.operator, text, canListValues, canSearchValues)
  ) {
    return {
      type: "field-values",
      fieldId,
      searchFieldId,
      canListValues,
      canSearchValues,
    };
  }
  return null;
};

export const renderValuePicker = (
  query: Lib.Query,
  stageIndex: number,
  props: ValuePickerProps<Lib.FilterClause>,
) => {
  const baseQuery = props.otherFilters
    ? replaceStageFilters(query, stageIndex, props.otherFilters)
    : query;
  return match(getValuePickerType(query, props))
    .with(
      { type: "field-values" },
      ({ fieldId, searchFieldId, canListValues, canSearchValues }) => (
        <Box miw="20rem">
          <FieldValuesList
            key={fieldId}
            {...props}
            baseQuery={baseQuery}
            stageIndex={stageIndex}
            fieldId={fieldId}
            searchFieldId={searchFieldId}
            canListValues={canListValues}
            canSearchValues={canSearchValues}
          />
        </Box>
      ),
    )
    .with({ type: "date" }, ({ column, pickerType }) => (
      <DateValuePicker
        query={query}
        stageIndex={stageIndex}
        column={column}
        type={pickerType}
        value={props.parts.values[0]}
        onChange={(value) =>
          props.onChange({ values: [value], shouldCommit: true })
        }
        onBack={props.onBack}
      />
    ))
    .with({ type: "number" }, ({ column }) => (
      <NumberValuePicker
        {...props}
        column={column}
        baseQuery={baseQuery}
        stageIndex={stageIndex}
      />
    ))
    .with(null, () => null)
    .exhaustive();
};
