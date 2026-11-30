import { tableApi } from "metabase/api";
import type { State } from "metabase/redux/store";
import type { Table, TableId } from "metabase-types/api";

import { useCachedQueries } from "./use-cached-queries";

const initiateTable = (id: TableId) =>
  tableApi.endpoints.getTable.initiate({ id });

const makeTableSelector = (id: TableId) => {
  const selectTable = tableApi.endpoints.getTable.select({ id });
  return (state: State) => selectTable(state).data;
};

/**
 * Loads each table of `tableIds` with `GET /api/table/:id` and returns them in the same order, or `undefined` until
 * all have loaded (and when one fails).
 */
export function useTables(tableIds: readonly TableId[]): Table[] | undefined {
  const { data: tables } = useCachedQueries(
    tableIds,
    initiateTable,
    makeTableSelector,
  );

  return tables.every((table): table is Table => table != null)
    ? tables
    : undefined;
}
