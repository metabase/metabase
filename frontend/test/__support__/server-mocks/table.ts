import fetchMock, { type CallLog } from "fetch-mock";

import type { ForeignKey, Table, TableId } from "metabase-types/api";

import { setupFieldEndpoints } from "./field";
import type { MockResponse } from "./types";
import { getRouteRequestBodies, parseObjectRequestBody } from "./util";

function escapeRegExp(value: string) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

export function setupTableEndpoints(
  table: Table,
  foreignKeys: ForeignKey[] = [],
) {
  fetchMock.get(`path:/api/table/${table.id}`, table);
  fetchMock.get(`path:/api/table/${table.id}/fks`, foreignKeys);
  fetchMock.put(
    `path:/api/table/${table.id}`,
    {},
    { name: `table-${table.id}-put` },
  );
  fetchMock.put(
    `path:/api/table/${table.id}/fields/order`,
    {},
    { name: `table-${table.id}-fields-order` },
  );
  fetchMock.post(
    `path:/api/table/${table.id}/rescan_values`,
    {},
    { name: `table-${table.id}-rescan-values` },
  );
  fetchMock.post(
    `path:/api/table/${table.id}/discard_values`,
    {},
    { name: `table-${table.id}-discard-values` },
  );
  fetchMock.post(
    `path:/api/table/${table.id}/sync_schema`,
    {},
    { name: `table-${table.id}-sync-schema` },
  );
  setupTableQueryMetadataEndpoint(table);
  table.fields?.forEach((field) => setupFieldEndpoints({ ...field, table }));
}

export function setupGetTableEndpoint(
  table: Table,
  {
    delay,
    response = table,
  }: {
    delay?: number;
    /** What the endpoint answers, such as a function that reads a store. */
    response?: MockResponse<Table>;
  } = {},
) {
  fetchMock.get(`path:/api/table/${table.id}`, response, { delay });
}

export function setupTableQueryMetadataEndpoint(
  table: Table,
  { response = table }: { response?: MockResponse<Table> } = {},
) {
  fetchMock.get(`path:/api/table/${table.id}/query_metadata`, response);
}

export function setupTableQueryMetadataEndpointError(
  tableId: TableId,
  message = "Table not found",
  { once = false }: { once?: boolean } = {},
) {
  const response = {
    status: 500,
    body: { message },
  };
  if (once) {
    fetchMock.getOnce(`path:/api/table/${tableId}/query_metadata`, response);
  } else {
    fetchMock.get(`path:/api/table/${tableId}/query_metadata`, response);
  }
}

export function setupTableQueryMetadataNotFoundEndpoint(tableId: TableId) {
  fetchMock.get(`path:/api/table/${tableId}/query_metadata`, {
    status: 404,
    body: "Not found.",
  });
}

/**
 * Serves the metadata of each table from a store that only the PUT handler
 * changes, the way the backend stores an update: PUT merges the request body
 * into the stored table.
 *
 * Register it before `setupTableEndpoints` and the helpers that call it:
 * fetch-mock answers with the first route that matches.
 */
export function setupTableStoreEndpoints(tables: Table[]) {
  const tablesById = new Map(
    tables.map((table): [TableId, Table] => [table.id, structuredClone(table)]),
  );
  const getStoredTable = (tableId: TableId) => {
    const table = tablesById.get(tableId);
    if (table == null) {
      throw new Error(`Table ${tableId} is not in the store`);
    }
    return table;
  };
  const getUpdateRouteName = (tableId: TableId) => `table-store-${tableId}-put`;

  tablesById.forEach((table) => {
    fetchMock.get(
      `path:/api/table/${table.id}/query_metadata`,
      () => structuredClone(getStoredTable(table.id)),
      { name: `table-store-${table.id}-query-metadata` },
    );
    fetchMock.put(
      `path:/api/table/${table.id}`,
      (call) => {
        const storedTable = getStoredTable(table.id);
        Object.assign(storedTable, parseObjectRequestBody(call));
        return structuredClone(storedTable);
      },
      { name: getUpdateRouteName(table.id) },
    );
  });

  return {
    /** A copy of the stored table. */
    getTable: (tableId: TableId) => structuredClone(getStoredTable(tableId)),
    /**
     * The stored tables themselves, for other handlers of the same fake
     * backend to read and change.
     */
    getStoredTables: () => [...tablesById.values()],
    /** The PUT bodies for the table, in the order they arrived. */
    getUpdateRequests: (tableId: TableId) =>
      getRouteRequestBodies(getUpdateRouteName(tableId)),
  };
}

export function setupTablesEndpoints(tables: Table[]) {
  fetchMock.get("path:/api/table", tables);
  tables.forEach((table) => setupTableEndpoints(table));
  setupTablesBulkEndpoints();
}

const hasSearchTerm = (call: CallLog) =>
  new URL(call.url).searchParams.has("term");

/**
 * `GET /api/table` without a search term, which the Data page's table tree
 * requests to summarize the tables of rows that aren't expanded.
 */
export function setupTableListEndpoint(tables: Table[]) {
  const name = "table-list";
  fetchMock.removeRoute(name);
  fetchMock.get({
    url: "path:/api/table",
    name,
    matcherFunction: (call) => !hasSearchTerm(call),
    response: tables,
  });
}

export function setupTableSearchEndpoint(tables: Table[]) {
  const name = "table-search";
  fetchMock.removeRoute(name);
  fetchMock.get({
    url: "path:/api/table",
    name,
    matcherFunction: hasSearchTerm,
    response: (call) => {
      const url = new URL(call.url);
      const term = url.searchParams.get("term") ?? "";
      const searchPattern = term.split("*").map(escapeRegExp).join(".*");
      const namePattern = new RegExp(`^${searchPattern}`, "i");
      const displayNamePattern = new RegExp(`(?:^| )${searchPattern}`, "i");

      return tables.filter(
        (table) =>
          namePattern.test(table.name) ||
          displayNamePattern.test(table.display_name ?? ""),
      );
    },
  });
}

export function setupTablesBulkEndpoints() {
  fetchMock.post(
    "path:/api/data-studio/table/rescan-values",
    {},
    { name: "tables-rescan-values" },
  );
  fetchMock.post(
    "path:/api/data-studio/table/sync-schema",
    {},
    { name: "tables-sync-schema" },
  );
  fetchMock.post(
    "path:/api/data-studio/table/discard-values",
    {},
    { name: "tables-discard-values" },
  );
}

export function setupUploadManagementEndpoint(tables: Table[]) {
  fetchMock.get("path:/api/ee/upload-management/tables", tables);
}

/**
 * mock the table deletion endpoint
 * @param failureId - the id of the table that should fail to delete, any other id will succeed
 */
export function setupDeleteUploadManagementDeleteEndpoint(failureId?: number) {
  fetchMock.delete(`glob:*/api/ee/upload-management/tables/*`, (call) => {
    return call.url.includes(`/${failureId}`)
      ? {
          throws: { data: { message: "It's dead Jim" } },
        }
      : // fetch-mock doesn't like returning true directly
        new Response(JSON.stringify(true), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
  });
}
