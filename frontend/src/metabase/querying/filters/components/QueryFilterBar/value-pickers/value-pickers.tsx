import { match } from "ts-pattern";

import type { ValuePickerProps } from "metabase/filter-bar";
import * as Lib from "metabase-lib";
import type { FieldId } from "metabase-types/api";

import { canListFieldValues } from "../../FilterPicker/FilterValuePicker/utils";

import { FieldValuesList } from "./FieldValuesList";

type ValuePickerType = { type: "field-values-list"; fieldId: FieldId };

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
  const { fieldId } = fieldInfo;
  if (fieldId == null || !canListFieldValues(fieldInfo)) {
    return null;
  }
  return { type: "field-values-list", fieldId };
};

export const renderValuePicker = (query: Lib.Query, props: ValuePickerProps) =>
  match(getValuePickerType(query, props.parts))
    .with({ type: "field-values-list" }, ({ fieldId }) => (
      <FieldValuesList {...props} fieldId={fieldId} />
    ))
    .with(null, () => null)
    .exhaustive();
