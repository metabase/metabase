import { t } from "ttag";

import { useGetFieldValuesQuery } from "metabase/api";
import type { ValuePickerProps } from "metabase/filter-bar";
import { getFieldOptions } from "metabase/querying/common/utils";
import { Center, Loader, Text } from "metabase/ui";
import type { FieldId } from "metabase-types/api";

import { CheckboxValueList } from "./CheckboxValueList";

type FieldValuesListProps = ValuePickerProps & {
  fieldId: FieldId;
};

export const FieldValuesList = ({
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
