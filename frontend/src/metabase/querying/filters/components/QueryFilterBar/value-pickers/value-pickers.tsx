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

type ValuePickerType =
  | {
      type: "field-values";
      fieldId: FieldId;
      searchFieldId: FieldId | null;
      remappedFieldId: FieldId | null;
      canListValues: boolean;
      canSearchValues: boolean;
    }
  | {
      type: "date";
      column: Lib.ColumnMetadata;
      pickerType: DatePickerValueType;
    };

const LIST_OPERATORS = ["=", "!="];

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
  if (Lib.isTemporal(column) || !LIST_OPERATORS.includes(operator.operator)) {
    return null;
  }

  const fieldInfo = Lib.fieldSearchInfo(query, column);
  const { fieldId, searchFieldId } = fieldInfo;
  if (fieldId == null) {
    return null;
  }

  const canListValues = canListFieldValues(fieldInfo);
  const canSearchValues = canSearchFieldValues(fieldInfo);
  if (!canListValues && !canSearchValues && text.trim() === "") {
    return null;
  }

  return {
    type: "field-values",
    fieldId,
    searchFieldId,
    remappedFieldId: canRemapFieldValues(fieldInfo) ? searchFieldId : null,
    canListValues,
    canSearchValues,
  };
};

export const renderValuePicker = (
  query: Lib.Query,
  stageIndex: number,
  props: ValuePickerProps<Lib.FilterClause>,
) =>
  match(getValuePickerType(query, props))
    .with(
      { type: "field-values" },
      ({
        fieldId,
        searchFieldId,
        remappedFieldId,
        canListValues,
        canSearchValues,
      }) => (
        <Box miw="20rem">
          <FieldValuesList
            {...props}
            baseQuery={
              props.otherFilters
                ? replaceStageFilters(query, stageIndex, props.otherFilters)
                : query
            }
            stageIndex={stageIndex}
            fieldId={fieldId}
            searchFieldId={searchFieldId}
            remappedFieldId={remappedFieldId}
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
    .with(null, () => null)
    .exhaustive();
