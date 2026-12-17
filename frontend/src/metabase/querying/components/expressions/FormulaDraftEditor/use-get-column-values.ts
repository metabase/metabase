import { useCallback } from "react";

import { fieldApi } from "metabase/api";
import type { GetColumnValues } from "metabase/querying/expressions";
import { type DispatchFn, useDispatch } from "metabase/redux";
import { delay } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import type { FieldValue } from "metabase-types/api";

const SEARCH_DELAY_MS = 300;
// values that only contain the search can crowd out the ones that start with it
const SEARCH_LIMIT = 100;

export function useGetColumnValues(query: Lib.Query): GetColumnValues {
  const dispatch = useDispatch();

  return useCallback(
    async (column, search, signal) => {
      try {
        const fieldInfo = Lib.fieldSearchInfo(query, column);
        const values = await fetchFieldValues(
          dispatch,
          fieldInfo,
          search,
          signal,
        );
        return filterTextValues(getTextValues(values), search);
      } catch {
        // the formula works without suggestions when the values can't load
        return [];
      }
    },
    [dispatch, query],
  );
}

/**
 * Searchable fields wait for a typed prefix, and only search their own values, so that the
 * matches are in the values that the formula compares. A request that started is never aborted,
 * because another picker can share it, and the editor ignores its late answer.
 */
async function fetchFieldValues(
  dispatch: DispatchFn,
  { fieldId, searchFieldId, hasFieldValues }: Lib.FieldSearchInfo,
  search: string,
  signal: AbortSignal,
): Promise<FieldValue[]> {
  if (fieldId !== null && hasFieldValues === "list") {
    const { values } = await dispatch(
      fieldApi.endpoints.getFieldValues.initiate(fieldId, { subscribe: false }),
    ).unwrap();
    return values;
  }
  const canSearch =
    fieldId !== null &&
    searchFieldId === fieldId &&
    hasFieldValues === "search" &&
    search.trim() !== "";
  if (!canSearch) {
    return [];
  }
  await delay(SEARCH_DELAY_MS, signal);
  if (signal.aborted) {
    return [];
  }
  return dispatch(
    fieldApi.endpoints.searchFieldValues.initiate(
      { fieldId, searchFieldId: fieldId, value: search, limit: SEARCH_LIMIT },
      { subscribe: false },
    ),
  ).unwrap();
}

function getTextValues(values: FieldValue[]) {
  return values
    .map(([value]) => value)
    .filter((value): value is string => typeof value === "string");
}

/** The values that contain `search`, the ones that start with it first. */
function filterTextValues(values: string[], search: string) {
  const text = search.toLowerCase();
  const matches = values.filter((value) => value.toLowerCase().includes(text));
  const startsWithText = (value: string) =>
    value.toLowerCase().startsWith(text);
  return [
    ...matches.filter(startsWithText),
    ...matches.filter((value) => !startsWithText(value)),
  ];
}
