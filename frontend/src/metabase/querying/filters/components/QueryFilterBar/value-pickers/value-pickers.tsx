import { match } from "ts-pattern";

import type { ValuePickerProps } from "metabase/filter-bar";
import { Box } from "metabase/ui";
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
  { parts, query: text }: ValuePickerProps,
): ValuePickerType | null => {
  const {
    column: { value: column },
    operator,
  } = parts;

  if (
    !Lib.isColumnMetadata(column) ||
    Lib.isBoolean(column) ||
    Lib.isTemporal(column) ||
    !LIST_OPERATORS.includes(operator.operator)
  ) {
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
  if (searchFieldId != null && fieldId !== searchFieldId) {
    // FIXME: Unimplemented (remapped values)
    return null;
  }

  return { type: "field-values", fieldId, canListValues, canSearchValues };
};

export const renderValuePicker = (query: Lib.Query, props: ValuePickerProps) =>
  match(getValuePickerType(query, props))
    .with(
      { type: "field-values" },
      ({ fieldId, canListValues, canSearchValues }) => (
        <Box w="20rem">
          <FieldValuesList
            {...props}
            fieldId={fieldId}
            canListValues={canListValues}
            canSearchValues={canSearchValues}
          />
        </Box>
      ),
    )
    .with(null, () => null)
    .exhaustive();
