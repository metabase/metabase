import { useEffect, useMemo } from "react";
import { shallowEqual } from "react-redux";

import { tableApi } from "metabase/api";
import { useDispatch, useSelector } from "metabase/redux";
import type { Table, TableId } from "metabase-types/api";

/**
 * Loads each table of `tableIds` with `GET /api/table/:id` and returns them in the same order, or `undefined` until
 * all have loaded (and when one fails).
 */
export function useTables(tableIds: readonly TableId[]): Table[] | undefined {
  const dispatch = useDispatch();

  // a new array with the same ids must not load again
  const tableIdsKey = tableIds.join(",");
  const stableTableIds = useMemo(
    () => (tableIdsKey === "" ? [] : tableIdsKey.split(",").map(Number)),
    [tableIdsKey],
  );

  // the selection can hold any number of tables, so one query hook per table is not possible
  useEffect(() => {
    const subscriptions = stableTableIds.map((id) =>
      dispatch(tableApi.endpoints.getTable.initiate({ id })),
    );
    return () => {
      subscriptions.forEach((subscription) => subscription.unsubscribe());
    };
  }, [dispatch, stableTableIds]);

  const tableSelectors = useMemo(
    () =>
      stableTableIds.map((id) => tableApi.endpoints.getTable.select({ id })),
    [stableTableIds],
  );

  const tables = useSelector(
    (state) => tableSelectors.map((selectTable) => selectTable(state).data),
    shallowEqual,
  );

  return useMemo(
    () =>
      tables.every((table): table is Table => table != null)
        ? tables
        : undefined,
    [tables],
  );
}
