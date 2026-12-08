import { match } from "ts-pattern";
import { t } from "ttag";

import { useGetFieldValuesQuery } from "metabase/api";
import type { ValuePickerProps } from "metabase/filter-bar";
import { getFieldOptions } from "metabase/querying/common/utils";
import { Center, Loader, Text } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { FieldId } from "metabase-types/api";

import { canListFieldValues } from "../FilterPicker/FilterValuePicker/utils";

import { CheckboxValueList } from "./CheckboxValueList";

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

type FieldValuesListProps = ValuePickerProps & {
  fieldId: FieldId;
};

const FieldValuesList = ({
  fieldId,
  parts,
  query,
  keys,
  onChange,
}: FieldValuesListProps) => {
  const { data, isLoading, isError } = useGetFieldValuesQuery(fieldId);

  if (isLoading) {
    return (
      <Center w="20rem" h="2.5rem">
        <Loader size="sm" />
      </Center>
    );
  } else if (isError) {
    return (
      <Text w="20rem" c="text-secondary" px="lg" py="lg">
        {t`An error occurred.`}
      </Text>
    );
  }

  const isFullList = data && data.values.length > 0 && !data.has_more_values;
  if (!isFullList) {
    return null;
  }

  return (
    <CheckboxValueList
      options={getFieldOptions(data.values)}
      selectedValues={parts.values.map(String)}
      query={query}
      keys={keys}
      onChange={(values) => onChange({ values, shouldCommit: false })}
    />
  );
};

export const renderValuePicker = (query: Lib.Query, props: ValuePickerProps) =>
  match(getValuePickerType(query, props.parts))
    .with({ type: "field-values-list" }, ({ fieldId }) => (
      <FieldValuesList {...props} fieldId={fieldId} />
    ))
    .with(null, () => null)
    .exhaustive();
