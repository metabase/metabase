import { useCallback } from "react";

import { fieldApi } from "metabase/api";
import type { GetColumnValues } from "metabase/querying/expressions";
import { type DispatchFn, useDispatch } from "metabase/redux";
import { delay } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import type { FieldValue } from "metabase-types/api";

const SEARCH_DELAY = 300;
// the server returns the first matches in alphabetical order, so a larger page leaves room
// for the values that start with the search
const SEARCH_LIMIT = 100;

type QueryRequest<T> = {
  unwrap: () => Promise<T>;
  unsubscribe: () => void;
};

export function useGetColumnValues(query: Lib.Query): GetColumnValues {
  const dispatch = useDispatch();

  return useCallback(
    async (column, search, limit, signal) => {
      try {
        const fieldInfo = Lib.fieldSearchInfo(query, column);
        const values = await fetchFieldValues(
          dispatch,
          fieldInfo,
          search,
          signal,
        );
        return filterTextValues(getTextValues(values), search).slice(0, limit);
      } catch {
        // the formula works without suggestions when the values can't load
        return [];
      }
    },
    [dispatch, query],
  );
}

/**
 * Searchable fields wait for a typed prefix. A request that started is never aborted, because
 * another picker can share it, and the editor ignores its late answer.
 */
async function fetchFieldValues(
  dispatch: DispatchFn,
  { fieldId, searchFieldId, hasFieldValues }: Lib.FieldSearchInfo,
  search: string,
  signal: AbortSignal,
): Promise<FieldValue[]> {
  if (fieldId !== null && hasFieldValues === "list") {
    const { values } = await getResult(
      dispatch(fieldApi.endpoints.getFieldValues.initiate(fieldId)),
    );
    return values;
  }
  const canSearch =
    fieldId !== null &&
    searchFieldId !== null &&
    hasFieldValues === "search" &&
    search !== "";
  if (!canSearch) {
    return [];
  }
  await delay(SEARCH_DELAY, signal);
  if (signal.aborted) {
    return [];
  }
  return getResult(
    dispatch(
      fieldApi.endpoints.searchFieldValues.initiate({
        fieldId,
        searchFieldId,
        value: search,
        limit: SEARCH_LIMIT,
      }),
    ),
  );
}

async function getResult<T>(request: QueryRequest<T>) {
  try {
    return await request.unwrap();
  } finally {
    request.unsubscribe();
  }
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
