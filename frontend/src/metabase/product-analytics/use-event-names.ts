import { useMemo } from "react";

import {
  skipToken,
  useGetFieldValuesQuery,
  useSearchFieldValuesQuery,
} from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";
import * as Lib from "metabase-lib";
import type { RowValue, Table } from "metabase-types/api";

import {
  type EventName,
  type EventNames,
  findEventNameColumn,
  getEventNames,
} from "./event-names";

const SEARCH_LIMIT = 100;

/**
 * The event table's event names, as current as its event name column's cached
 * values. It has no names while they load or when they can't be loaded. `null`
 * without an event name column, and until the event query and table are known.
 */
export const useEventNames = (
  eventQuery: Lib.Query | undefined,
  table: Table | undefined,
): EventNames | null => {
  const column = useMemo(
    () =>
      eventQuery !== undefined && table !== undefined
        ? findEventNameColumn(eventQuery, table)
        : undefined,
    [eventQuery, table],
  );
  const fieldInfo =
    eventQuery !== undefined && column !== undefined
      ? Lib.fieldSearchInfo(eventQuery, column)
      : undefined;
  // Only a "list" column has cached values.
  const { data, isLoading } = useGetFieldValuesQuery(
    fieldInfo?.hasFieldValues === "list" && fieldInfo.fieldId !== null
      ? fieldInfo.fieldId
      : skipToken,
  );
  const shouldSearchOnServer =
    fieldInfo?.hasFieldValues === "search" || data?.has_more_values === true;

  return useMemo(
    () =>
      eventQuery !== undefined && column !== undefined
        ? {
            eventQuery,
            column,
            names: data !== undefined ? getEventNames(data.values) : [],
            isLoading,
            shouldSearchOnServer,
          }
        : null,
    [eventQuery, column, data, isLoading, shouldSearchOnServer],
  );
};

type EventNameSearch = {
  /** Names that `eventNames` lacks. */
  foundNames: EventName[];
  isSearching: boolean;
  /** Whether the last search failed. */
  isError: boolean;
};

const NO_NAMES: EventName[] = [];

/**
 * Searches the database for event names, when the column has more of them than
 * `eventNames`. It matches names as they're stored, not as they're shown. The
 * names of the last search stay until the next one is done.
 */
export const useEventNameSearch = (
  eventNames: EventNames | null,
  searchText: string,
): EventNameSearch => {
  const searchValue =
    eventNames?.shouldSearchOnServer === true ? searchText.trim() : "";
  const debouncedValue = useDebouncedValue(
    searchValue,
    SEARCH_DEBOUNCE_DURATION,
  );
  const fieldInfo =
    eventNames !== null
      ? Lib.fieldSearchInfo(eventNames.eventQuery, eventNames.column)
      : undefined;
  const { data, isFetching, isError } = useSearchFieldValuesQuery(
    searchValue !== "" &&
      debouncedValue !== "" &&
      fieldInfo?.fieldId != null &&
      fieldInfo.searchFieldId != null
      ? {
          fieldId: fieldInfo.fieldId,
          searchFieldId: fieldInfo.searchFieldId,
          value: debouncedValue,
          limit: SEARCH_LIMIT,
        }
      : skipToken,
  );

  const foundNames = useMemo(() => {
    if (data === undefined || eventNames === null) {
      return NO_NAMES;
    }
    const listedValues = new Set<RowValue>(
      eventNames.names.map(({ value }) => value),
    );
    return getEventNames(
      data.filter(([value]) => !listedValues.has(value)),
      eventNames.names,
    );
  }, [data, eventNames]);

  return {
    foundNames: searchValue !== "" ? foundNames : NO_NAMES,
    isSearching:
      searchValue !== "" && (isFetching || searchValue !== debouncedValue),
    isError,
  };
};
