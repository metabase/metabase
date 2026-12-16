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
import * as Lib from "metabase-lib";
import type { FieldId, FieldValue } from "metabase-types/api";

import { useValueCounts } from "../stats/use-value-counts";

import { CheckboxValueList } from "./CheckboxValueList";

const PICKER_MESSAGE_HEIGHT = "3.5rem";

const PickerMessage = ({ children }: { children: string }) => (
  <Ellipsified
    h={PICKER_MESSAGE_HEIGHT}
    lh={PICKER_MESSAGE_HEIGHT}
    w={0}
    miw="100%"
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

const SEARCH_LIMIT = 100;
const SEARCH_DELAY_MS = 250;

type FieldValuesListProps = ValuePickerProps<Lib.FilterClause> & {
  fieldId: FieldId;
  /** Differs from `fieldId` when values are remapped, e.g. product title for product ID */
  searchFieldId: FieldId | null;
  canListValues: boolean;
  canSearchValues: boolean;
  baseQuery: Lib.Query;
  stageIndex: number;
};

type FieldValuesState = {
  values: FieldValue[];
  isLoading: boolean;
  isError: boolean;
  canShowList: boolean;
  canSelectAll: boolean;
  shouldShowSearchPrompt: boolean;
};

// If we can list all field values, we fetch once and filter client-side.
// If there's too many values to list or if a field is searchable but not listable,
// we search server-side (with debounce) by the search field. Without a search
// field, we filter the values we could fetch client-side.
const useFieldValues = ({
  fieldId,
  searchFieldId,
  canListValues,
  canSearchValues,
  parts,
  query,
}: FieldValuesListProps): FieldValuesState => {
  const list = useGetFieldValuesQuery(canListValues ? fieldId : skipToken);
  const fieldData = list.data;
  const canShowFullList = fieldData != null && canShowListPicker(fieldData);
  const canSearch =
    !canShowFullList &&
    canShowSearchPicker(canListValues, canSearchValues, fieldData);

  const searchText = query.trim();
  const searchQuery = useDebouncedValue(searchText, SEARCH_DELAY_MS);
  const isSearching = canSearch && searchFieldId != null && searchText !== "";
  const search = useSearchFieldValuesQuery(
    isSearching && searchQuery !== ""
      ? {
          fieldId,
          searchFieldId,
          value: searchQuery,
          limit: SEARCH_LIMIT,
        }
      : skipToken,
  );
  const isSearchLoading =
    isSearching && (search.isFetching || searchQuery !== searchText);

  const values =
    isSearching && search.data ? search.data : (fieldData?.values ?? []);

  return {
    values,
    isLoading: list.isLoading || isSearchLoading,
    isError: list.isError || search.isError,
    canShowList: canShowFullList || canSearch,
    canSelectAll: canShowFullList,
    shouldShowSearchPrompt:
      values.length === 0 && parts.values.length === 0 && searchText === "",
  };
};

export const FieldValuesList = (props: FieldValuesListProps) => {
  const { parts, query, keys, baseQuery, stageIndex, onChange } = props;
  const {
    values,
    isLoading,
    isError,
    canShowList,
    canSelectAll,
    shouldShowSearchPrompt,
  } = useFieldValues(props);
  const column = parts.column.value;
  const counts = useValueCounts({
    query: baseQuery,
    stageIndex,
    column: canSelectAll && Lib.isColumnMetadata(column) ? column : null,
  });

  if (isLoading) {
    return <PickerLoader />;
  } else if (isError) {
    return <FreeTextMessage query={query} fallback={t`An error occurred.`} />;
  } else if (!canShowList) {
    return <FreeTextMessage query={query} />;
  } else if (shouldShowSearchPrompt) {
    return <PickerMessage>{t`Search by ${parts.column.label}`}</PickerMessage>;
  }

  return (
    <CheckboxValueList
      options={getFieldOptions(values)}
      selectedValues={parts.values.map(String)}
      query={query}
      keys={keys}
      allowSelectAll={canSelectAll}
      counts={counts}
      emptyMessage={<FreeTextMessage query={query} />}
      onChange={(newValues) =>
        onChange({ values: newValues, shouldCommit: false })
      }
    />
  );
};
