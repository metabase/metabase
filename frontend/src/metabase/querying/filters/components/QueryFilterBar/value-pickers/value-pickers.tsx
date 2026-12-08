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
  fieldInfo: Lib.FieldSearchInfo & { fieldId: FieldId };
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
  const { fieldId } = fieldInfo;
  const hasValues =
    canListFieldValues(fieldInfo) || canSearchFieldValues(fieldInfo);
  if (fieldId == null || !hasValues) {
    return null;
  }
  return { type: "field-values", fieldInfo: { ...fieldInfo, fieldId } };
};

export const renderValuePicker = (query: Lib.Query, props: ValuePickerProps) =>
  match(getValuePickerType(query, props.parts))
    .with({ type: "field-values" }, ({ fieldInfo }) => (
      <FieldValuesList {...props} fieldInfo={fieldInfo} />
    ))
    .with(null, () => null)
    .exhaustive();
