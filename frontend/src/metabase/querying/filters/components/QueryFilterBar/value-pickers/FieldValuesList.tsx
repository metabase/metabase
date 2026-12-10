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
import { Center, Ellipsified, Loader } from "metabase/ui";
import type { FieldId, FieldValue } from "metabase-types/api";

import { CheckboxValueList } from "./CheckboxValueList";

const PICKER_MESSAGE_HEIGHT = "3.5rem";

const PickerMessage = ({ children }: { children: string }) => (
  <Ellipsified
    h={PICKER_MESSAGE_HEIGHT}
    lh={PICKER_MESSAGE_HEIGHT}
    fz="md"
    c="text-secondary"
    px="lg"
  >
    {children}
  </Ellipsified>
);

const PickerLoader = () => (
  <Center h={PICKER_MESSAGE_HEIGHT}>
    <Loader size="sm" />
  </Center>
);

const FreeTextMessage = ({
  query,
  fallback,
}: {
  query: string;
  fallback?: string;
}) => {
  const text = query.trim();
  const message = text !== "" ? t`Press Enter to add “${text}”` : fallback;
  return message ? <PickerMessage>{message}</PickerMessage> : null;
};

type FieldValuesListProps = ValuePickerProps & {
  fieldId: FieldId;
  canListValues: boolean;
  canSearchValues: boolean;
};

export const FieldValuesList = ({
  fieldId,
  canListValues,
  canSearchValues,
  ...props
}: FieldValuesListProps) => {
  const {
    data: fieldData,
    isLoading,
    isError,
  } = useGetFieldValuesQuery(canListValues ? fieldId : skipToken);

  const fieldValues = fieldData?.values ?? [];

  if (isLoading) {
    return <PickerLoader />;
  } else if (isError) {
    return (
      <FreeTextMessage query={props.query} fallback={t`An error occurred.`} />
    );
  } else if (fieldData && canShowListPicker(fieldData)) {
    return (
      <ValueList
        {...props}
        values={fieldValues}
        allowSelectAll
        isLoading={false}
      />
    );
  } else if (canShowSearchPicker(canListValues, canSearchValues, fieldData)) {
    return (
      <SearchValueList
        {...props}
        fieldId={fieldId}
        initialValues={fieldValues}
      />
    );
  }
  return <FreeTextMessage query={props.query} />;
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
  const isLoading =
    searchText !== "" && (isFetching || searchQuery !== searchText);

  if (isError) {
    return <FreeTextMessage query={query} fallback={t`An error occurred.`} />;
  } else if (
    initialValues.length === 0 &&
    parts.values.length === 0 &&
    searchText === ""
  ) {
    return <PickerMessage>{t`Search by ${parts.column.label}`}</PickerMessage>;
  }

  return (
    <ValueList
      {...props}
      values={searchText !== "" && data ? data : initialValues}
      allowSelectAll={false}
      isLoading={isLoading}
    />
  );
};

type ValueListProps = ValuePickerProps & {
  values: FieldValue[];
  allowSelectAll: boolean;
  isLoading: boolean;
};

const ValueList = ({
  values,
  allowSelectAll,
  isLoading,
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
    topContent={isLoading && <PickerLoader />}
    emptyMessage={
      isLoading ? <PickerLoader /> : <FreeTextMessage query={query} />
    }
    onChange={(newValues) =>
      onChange({ values: newValues, shouldCommit: false })
    }
  />
);
