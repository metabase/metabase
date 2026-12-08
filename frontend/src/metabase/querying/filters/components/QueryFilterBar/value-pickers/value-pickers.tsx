import { match } from "ts-pattern";

import type { ValuePickerProps } from "metabase/filter-bar";
import * as Lib from "metabase-lib";
import type { FieldId } from "metabase-types/api";

import {
  canListFieldValues,
  canSearchFieldValues,
} from "../../FilterPicker/FilterValuePicker/utils";

import { FieldValuesList } from "./FieldValuesList";

type ValuePickerType = {
  type: "field-values";
  fieldId: FieldId;
  canListValues: boolean;
  canSearchValues: boolean;
};

const LIST_OPERATORS = ["=", "!="];

const getValuePickerType = (
  query: Lib.Query,
  { column: { value: column }, operator }: ValuePickerProps["parts"],
): ValuePickerType | null => {
  const isListColumn =
    Lib.isColumnMetadata(column) &&
    !Lib.isBoolean(column) &&
    !Lib.isTemporal(column);
  if (!isListColumn || !LIST_OPERATORS.includes(operator.operator)) {
    return null;
  }
  const fieldInfo = Lib.fieldSearchInfo(query, column);
  const { fieldId, searchFieldId } = fieldInfo;
  if (fieldId == null) {
    return null;
  }

  const canListValues = canListFieldValues(fieldInfo);
  const canSearchValues = canSearchFieldValues(fieldInfo);
  if (!canListValues && !canSearchValues) {
    return null;
  }
  if (searchFieldId != null && fieldId !== searchFieldId) {
    // FIXME: Unimplemented (remapped values)
    return null;
  }

  return { type: "field-values", fieldId, canListValues, canSearchValues };
};

export const renderValuePicker = (query: Lib.Query, props: ValuePickerProps) =>
  match(getValuePickerType(query, props.parts))
    .with(
      { type: "field-values" },
      ({ fieldId, canListValues, canSearchValues }) => (
        <FieldValuesList
          {...props}
          fieldId={fieldId}
          canListValues={canListValues}
          canSearchValues={canSearchValues}
        />
      ),
    )
    .with(null, () => null)
    .exhaustive();
