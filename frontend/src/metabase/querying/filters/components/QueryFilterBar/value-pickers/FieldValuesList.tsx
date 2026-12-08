import { skipToken } from "@reduxjs/toolkit/query/react";
import { t } from "ttag";

import {
  useGetFieldValuesQuery,
  useSearchFieldValuesQuery,
} from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import type { ValuePickerProps } from "metabase/filter-bar";
import {
  canShowListPicker,
  canShowSearchPicker,
} from "metabase/querying/common/components/FieldValuePicker/utils";
import { getFieldOptions } from "metabase/querying/common/utils";
import { Center, Loader, Text } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { FieldId, FieldValue } from "metabase-types/api";

import {
  canListFieldValues,
  canSearchFieldValues,
} from "../../FilterPicker/FilterValuePicker/utils";

import { CheckboxValueList } from "./CheckboxValueList";

const PickerMessage = ({ children }: { children: string }) => (
  <Text w="20rem" c="text-secondary" px="lg" py="lg">
    {children}
  </Text>
);

const PickerError = () => (
  <PickerMessage>{t`An error occurred.`}</PickerMessage>
);

const PickerLoader = () => (
  <Center w="20rem" h="2.5rem">
    <Loader size="sm" />
  </Center>
);

type FieldValuesListProps = ValuePickerProps & {
  fieldInfo: Lib.FieldSearchInfo & { fieldId: FieldId };
};

export const FieldValuesList = ({
  fieldInfo,
  ...props
}: FieldValuesListProps) => {
  const { fieldId, searchFieldId } = fieldInfo;

  const canListValues = canListFieldValues(fieldInfo);
  const canSearchValues = canSearchFieldValues(fieldInfo);
  const {
    data: fieldData,
    isLoading,
    isError,
  } = useGetFieldValuesQuery(canListValues ? fieldId : skipToken);

  if (searchFieldId && fieldId !== searchFieldId) {
    // FIXME: Unimplemented (remapped values)
    return null;
  }

  const fieldValues = fieldData?.values ?? [];

  if (isLoading) {
    return <PickerLoader />;
  } else if (isError) {
    return <PickerError />;
  } else if (fieldData && canShowListPicker(fieldData)) {
    return <ValueList {...props} values={fieldValues} allowSelectAll />;
  } else if (canShowSearchPicker(canListValues, canSearchValues, fieldData)) {
    return (
      <SearchValueList
        {...props}
        fieldId={fieldId}
        initialValues={fieldValues}
      />
    );
  }
  return null;
};

type SearchValueListProps = ValuePickerProps & {
  fieldId: FieldId;
  initialValues: FieldValue[];
};

const SEARCH_LIMIT = 100;
const SEARCH_DELAY_MS = 250;

const SearchValueList = ({
  fieldId,
  initialValues,
  ...props
}: SearchValueListProps) => {
  const { parts, query } = props;
  const searchText = query.trim();
  const searchQuery = useDebouncedValue(searchText, SEARCH_DELAY_MS);

  const { data, isError, isFetching } = useSearchFieldValuesQuery(
    searchQuery.length > 0
      ? {
          fieldId,
          searchFieldId: fieldId,
          value: searchQuery,
          limit: SEARCH_LIMIT,
        }
      : skipToken,
  );
  const hasInitialValues = initialValues.length > 0;

  if (isError) {
    return <PickerError />;
  } else if (
    !hasInitialValues &&
    parts.values.length === 0 &&
    searchText === ""
  ) {
    return <PickerMessage>{t`Search by ${parts.column.label}`}</PickerMessage>;
  } else if (
    !hasInitialValues &&
    searchText !== "" &&
    !data &&
    (isFetching || searchQuery !== searchText)
  ) {
    return <PickerLoader />;
  }

  return (
    <ValueList
      {...props}
      values={searchText !== "" && data ? data : initialValues}
      allowSelectAll={false}
    />
  );
};

type ValueListProps = ValuePickerProps & {
  values: FieldValue[];
  allowSelectAll: boolean;
};

const ValueList = ({
  values,
  allowSelectAll,
  parts,
  query,
  keys,
  onChange,
}: ValueListProps) => (
  <CheckboxValueList
    options={getFieldOptions(values)}
    selectedValues={parts.values.map(String)}
    query={query}
    keys={keys}
    allowSelectAll={allowSelectAll}
    onChange={(newValues) =>
      onChange({ values: newValues, shouldCommit: false })
    }
  />
);
