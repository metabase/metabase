import fetchMock, { type CallLog } from "fetch-mock";
import _ from "underscore";

import type {
  Database,
  DatabaseId,
  Table,
  TableId,
  TablePublishingInfo,
} from "metabase-types/api";
import {
  createMockBulkTableInfo,
  createMockBulkTableSelectionInfo,
  createMockCollection,
  createMockCollectionItem,
  createMockPublishTablesResponse,
} from "metabase-types/api/mocks";
import { isObject } from "metabase-types/guards";

import {
  setupCollectionItemsEndpoint,
  setupGetCollectionEndpoint,
} from "./collection";
import { setupLibraryStoreEndpoints } from "./library";
import { setupTableStoreEndpoints } from "./table";
import { getRouteRequestBodies, parseRequestBody } from "./util";

const TABLE_PUBLISHING_INFO_ROUTE = "table-publishing-info";

export function setupTableSelectionInfoEndpoint(
  response = createMockBulkTableSelectionInfo(),
) {
  fetchMock.post("path:/api/data-studio/table/selection", response);
}

export function setupPublishTablesEndpoint(
  response = createMockPublishTablesResponse(),
) {
  fetchMock.post("path:/api/ee/data-studio/table/publish-tables", response);
}

export function setupPublishTablesEndpointError() {
  fetchMock.post("path:/api/ee/data-studio/table/publish-tables", {
    status: 500,
  });
}

export function setupUnpublishTablesEndpoint() {
  fetchMock.post("path:/api/ee/data-studio/table/unpublish-tables", {
    status: 204,
  });
}

export function setupUnpublishTablesEndpointError() {
  fetchMock.post("path:/api/ee/data-studio/table/unpublish-tables", {
    status: 500,
  });
}

export function setupTablePublishingInfoEndpoint(
  tableId: TableId,
  response: TablePublishingInfo | null,
) {
  fetchMock.removeRoute(TABLE_PUBLISHING_INFO_ROUTE);
  fetchMock.get(
    `path:/api/ee/data-studio/table/${tableId}/publishing-info`,
    response ?? { status: 204 },
    { name: TABLE_PUBLISHING_INFO_ROUTE },
  );
}

export function setupTablePublishingInfoEndpointError(tableId: TableId) {
  fetchMock.removeRoute(TABLE_PUBLISHING_INFO_ROUTE);
  fetchMock.get(
    `path:/api/ee/data-studio/table/${tableId}/publishing-info`,
    { status: 500 },
    { name: TABLE_PUBLISHING_INFO_ROUTE },
  );
}

type DataStudioTableStoreOpts = {
  databases: Database[];
  /** Whether the Library exists before the test creates it. */
  hasLibrary?: boolean;
};

type TableSelectors = {
  table_ids?: TableId[];
  schema_ids?: string[];
  database_ids?: DatabaseId[];
};

const TABLE_EDIT_ATTRIBUTES = [
  "owner_user_id",
  "owner_email",
  "data_layer",
  "entity_type",
  "data_source",
] as const;

const DATA_STUDIO_TABLE_STORE_ROUTES = {
  edit: "data-studio-table-store-edit",
  publish: "data-studio-table-store-publish",
  unpublish: "data-studio-table-store-unpublish",
};

/**
 * A table backend that keeps state. The table lists of the tree, the search,
 * the table metadata and the bulk selection read the stored tables. Each write
 * changes them inside the handler of its own request, the way the backend
 * expands the database, schema and table selectors
 * (data_studio/api/table_test.clj `bulk-edit-test`). Publishing moves tables
 * into the "Data" collection of the Library, which a POST can create.
 *
 * Register it before `setupDatabasesEndpoints`, `setupLibraryEndpoints` and
 * the other generic mocks: fetch-mock answers with the first route that
 * matches.
 */
export function setupDataStudioTableStoreEndpoints({
  databases,
  hasLibrary = true,
}: DataStudioTableStoreOpts) {
  const libraryId = 6464;
  const dataCollectionId = 10;
  const dataCollection = createMockCollection({
    id: dataCollectionId,
    name: "Data",
    type: "library-data",
    can_write: true,
    location: `/${libraryId}/`,
  });
  const tableStore = setupTableStoreEndpoints(
    databases.flatMap((database) =>
      (database.tables ?? []).map((table) => ({
        ...table,
        db_id: database.id,
      })),
    ),
  );
  const resolveSelectors = ({
    table_ids = [],
    schema_ids = [],
    database_ids = [],
  }: TableSelectors) =>
    tableStore
      .getStoredTables()
      .filter(
        (table) =>
          table_ids.includes(table.id) ||
          database_ids.includes(table.db_id) ||
          schema_ids.includes(`${table.db_id}:${table.schema}`),
      );

  databases.forEach((database) => {
    const schemaNames = _.uniq(
      (database.tables ?? []).map((table) => table.schema),
    );
    schemaNames.forEach((schema) => {
      fetchMock.get(
        `path:/api/database/${database.id}/schema/${encodeURIComponent(schema)}`,
        () =>
          tableStore
            .getStoredTables()
            .filter(
              (table) => table.db_id === database.id && table.schema === schema,
            )
            .map((table) => structuredClone(table)),
        { name: `data-studio-table-store-${database.id}-schema-${schema}` },
      );
    });
  });

  fetchMock.get(
    "path:/api/table",
    (call) => {
      const term = new URL(call.url).searchParams.get("term") ?? "";
      return tableStore
        .getStoredTables()
        .filter((table) =>
          [table.name, table.display_name].some((name) =>
            name.toLowerCase().startsWith(term.toLowerCase()),
          ),
        )
        .map((table) => structuredClone(table));
    },
    { name: "data-studio-table-store-search" },
  );

  fetchMock.post(
    "path:/api/data-studio/table/edit",
    (call) => {
      const body = getTableEditBody(call);
      const attributes = _.pick(body, ...TABLE_EDIT_ATTRIBUTES);
      resolveSelectors(body).forEach((table) =>
        Object.assign(table, attributes),
      );
      return {};
    },
    { name: DATA_STUDIO_TABLE_STORE_ROUTES.edit },
  );

  fetchMock.post(
    "path:/api/data-studio/table/selection",
    (call) => {
      const tables = resolveSelectors(getTableEditBody(call));
      const [table] = tables;
      return createMockBulkTableSelectionInfo({
        selected_table:
          tables.length === 1
            ? createMockBulkTableInfo({
                id: table.id,
                db_id: table.db_id,
                name: table.name,
                display_name: table.display_name,
                schema: table.schema,
                is_published: table.collection != null,
              })
            : null,
      });
    },
    { name: "data-studio-table-store-selection" },
  );

  fetchMock.post(
    "path:/api/ee/data-studio/table/publish-tables",
    (call) => {
      const targetCollection = createMockCollection({
        id: dataCollection.id,
        name: dataCollection.name,
      });
      resolveSelectors(getTableEditBody(call)).forEach((table) => {
        table.collection = targetCollection;
      });
      return createMockPublishTablesResponse({
        target_collection: targetCollection,
      });
    },
    { name: DATA_STUDIO_TABLE_STORE_ROUTES.publish },
  );

  fetchMock.post(
    "path:/api/ee/data-studio/table/unpublish-tables",
    (call) => {
      resolveSelectors(getTableEditBody(call)).forEach((table) => {
        table.collection = null;
      });
      return { status: 204 };
    },
    { name: DATA_STUDIO_TABLE_STORE_ROUTES.unpublish },
  );

  setupLibraryStoreEndpoints({
    hasLibrary,
    library: { id: libraryId, below: ["table"] },
  });
  setupCollectionItemsEndpoint({
    collection: { id: libraryId },
    collectionItems: [
      createMockCollectionItem({
        id: dataCollectionId,
        name: dataCollection.name,
        model: "collection",
        type: dataCollection.type,
        can_write: dataCollection.can_write,
        location: dataCollection.location,
        here: ["table", "collection"],
        below: ["table", "collection"],
      }),
    ],
  });
  setupGetCollectionEndpoint(dataCollection);
  setupGetCollectionEndpoint(
    createMockCollection({ id: "root", name: "Our analytics" }),
  );

  return {
    getTable: tableStore.getTable,
    /** The PUT bodies for one table, in the order they arrived. */
    getTableUpdateRequests: tableStore.getUpdateRequests,
    /** The bulk edit bodies, in the order they arrived. */
    getEditRequests: () =>
      getRouteRequestBodies(DATA_STUDIO_TABLE_STORE_ROUTES.edit),
    /** The publish bodies, in the order they arrived. */
    getPublishRequests: () =>
      getRouteRequestBodies(DATA_STUDIO_TABLE_STORE_ROUTES.publish),
    /** The unpublish bodies, in the order they arrived. */
    getUnpublishRequests: () =>
      getRouteRequestBodies(DATA_STUDIO_TABLE_STORE_ROUTES.unpublish),
  };
}

type TableEditBody = TableSelectors &
  Partial<Pick<Table, (typeof TABLE_EDIT_ATTRIBUTES)[number]>>;

function getTableEditBody(call: CallLog): TableEditBody {
  const body = parseRequestBody(call);
  return isTableEditBody(body) ? body : {};
}

function isTableEditBody(body: unknown): body is TableEditBody {
  if (!isObject(body)) {
    return false;
  }
  const selectors = [
    "table_ids" in body ? body.table_ids : [],
    "schema_ids" in body ? body.schema_ids : [],
    "database_ids" in body ? body.database_ids : [],
  ];
  return selectors.every(Array.isArray);
}
