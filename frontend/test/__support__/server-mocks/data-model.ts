import fetchMock from "fetch-mock";
import _ from "underscore";

import type {
  Database,
  DatasetColumn,
  Field,
  FieldId,
  RowValue,
  Table,
  TableFieldOrder,
  TableId,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockFieldValues,
} from "metabase-types/api/mocks";

import {
  getRouteRequestBodies,
  parseObjectRequestBody,
  parseRequestBody,
} from "./util";

type DataModelStoreOpts = {
  /** The database, with its tables and their fields in database order. */
  database: Database;
  /**
   * The values of each field, in ascending order of the primary key of its
   * table. The preview queries and the field values read them.
   */
  columnValues?: Partial<Record<FieldId, RowValue[]>>;
  /**
   * The query parameters that each data model request must carry. A request
   * without them falls through to the routes registered after the store.
   */
  query?: Record<string, string>;
  /** The preview queries return no rows. */
  isEmpty?: boolean;
};

export type DataModelDatasetRequest = {
  body: unknown;
  sourceTableId: TableId | undefined;
  /** The fields of the `fields` clause, empty without one. */
  fieldIds: FieldId[];
  orderBy: { direction: "asc" | "desc"; fieldId: FieldId }[];
  limit: number | undefined;
};

const ROUTE_PREFIX = "data-model-store";

/**
 * A backend for the data model pages that keeps state: PUT /api/field/:id
 * changes the field that later requests return, and PUT /api/table/:id the
 * table. A new `field_order` moves the fields of the table into the positions
 * that the backend computes for it. POST /api/dataset answers the preview
 * queries from `columnValues`.
 *
 * Register it before the generic mocks: fetch-mock answers with the first
 * route that matches.
 */
export function setupDataModelStoreEndpoints({
  database,
  columnValues = {},
  query,
  isEmpty = false,
}: DataModelStoreOpts) {
  const initialTables = database.tables ?? [];
  const tables = initialTables.map((table) => ({ ...table }));
  const fields = new Map<FieldId, Field>(
    initialTables.flatMap((table) =>
      (table.fields ?? []).map((field): [FieldId, Field] => [
        getFieldId(field),
        field,
      ]),
    ),
  );

  // in database order: Map#set keeps the place of a key that is updated
  const getTableFields = (tableId: TableId) =>
    Array.from(fields.values()).filter((field) => field.table_id === tableId);
  const getTable = (tableId: TableId): Table => {
    const table = tables.find((table) => table.id === tableId);
    if (!table) {
      throw new Error(`Unknown table ${tableId}`);
    }
    return { ...table, fields: getTableFields(tableId) };
  };
  const getField = (fieldId: FieldId) => {
    const field = fields.get(fieldId);
    if (!field) {
      throw new Error(`Unknown field ${fieldId}`);
    }
    return field;
  };
  const updateTable = (tableId: TableId, body: Record<string, unknown>) => {
    const index = tables.findIndex((table) => table.id === tableId);
    tables[index] = { ...tables[index], ...body };
    const fieldOrder = body.field_order;
    if (isTableFieldOrder(fieldOrder)) {
      getFieldsInOrder(getTableFields(tableId), fieldOrder).forEach(
        (field, position) =>
          fields.set(getFieldId(field), { ...field, position }),
      );
    }
    return getTable(tableId);
  };
  const getQueriedFieldIds = ({
    fieldIds,
    sourceTableId,
  }: DataModelDatasetRequest): FieldId[] => {
    if (fieldIds.length > 0) {
      return fieldIds;
    }
    const sourceTable = initialTables.find(
      (table) => table.id === sourceTableId,
    );
    return (sourceTable?.fields ?? [])
      .map(getFieldId)
      .filter((fieldId) => columnValues[fieldId] != null);
  };

  // fetch-mock fails each request that a route with `query: undefined` matches.
  const queryMatcher = query != null ? { query } : {};

  fetchMock.get({
    url: "path:/api/database",
    ...queryMatcher,
    response: () => ({ data: [getDatabase()], total: 1 }),
    name: routeName("database-list"),
  });
  fetchMock.get({
    url: `path:/api/database/${database.id}`,
    ...queryMatcher,
    response: () => getDatabase(),
    name: routeName("database"),
  });
  fetchMock.get({
    url: `path:/api/database/${database.id}/schemas`,
    ...queryMatcher,
    response: () => _.uniq(tables.map((table) => table.schema)),
    name: routeName("database-schemas"),
  });
  _.uniq(tables.map((table) => table.schema)).forEach((schema) => {
    fetchMock.get({
      url: `path:/api/database/${database.id}/schema/${encodeURIComponent(schema)}`,
      ...queryMatcher,
      response: () =>
        tables
          .filter((table) => table.schema === schema)
          .map((table) => getTable(table.id)),
      name: routeName(`database-schema-${schema}`),
    });
  });
  fetchMock.get({
    url: `path:/api/database/${database.id}/idfields`,
    ...queryMatcher,
    response: () =>
      Array.from(fields.values())
        .filter((field) => field.semantic_type === "type/PK")
        .map((field) => ({
          ...field,
          table: { ...getTable(Number(field.table_id)), fields: undefined },
        })),
    name: routeName("database-idfields"),
  });

  tables.forEach((table) => {
    fetchMock.get({
      url: `path:/api/table/${table.id}/query_metadata`,
      query: { include_sensitive_fields: "true", ...query },
      response: () => getTable(table.id),
      name: routeName(`table-${table.id}-query-metadata`),
    });
    fetchMock.get(`path:/api/table/${table.id}/fks`, [], {
      name: routeName(`table-${table.id}-fks`),
    });
    fetchMock.put(
      `path:/api/table/${table.id}`,
      (call) => updateTable(table.id, parseObjectRequestBody(call)),
      { name: routeName(`table-${table.id}-put`) },
    );
  });

  fields.forEach((_field, fieldId) => {
    fetchMock.get(`path:/api/field/${fieldId}`, () => getField(fieldId), {
      name: routeName(`field-${fieldId}-get`),
    });
    fetchMock.put(
      `path:/api/field/${fieldId}`,
      (call) => {
        const field = {
          ...getField(fieldId),
          ...parseObjectRequestBody(call),
        };
        fields.set(fieldId, field);
        return field;
      },
      { name: routeName(`field-${fieldId}-put`) },
    );
    fetchMock.get(
      `path:/api/field/${fieldId}/values`,
      () =>
        createMockFieldValues({
          field_id: fieldId,
          // a field with a custom mapping has a display value for each value
          values: (columnValues[fieldId] ?? []).map((value) =>
            hasCustomMapping(getField(fieldId))
              ? [value, `${value} remapped`]
              : [value],
          ),
        }),
      { name: routeName(`field-${fieldId}-values`) },
    );
    fetchMock.post(
      `path:/api/field/${fieldId}/values`,
      {},
      { name: routeName(`field-${fieldId}-values-post`) },
    );
    fetchMock.post(
      `path:/api/field/${fieldId}/discard_values`,
      {},
      { name: routeName(`field-${fieldId}-discard-values`) },
    );
    fetchMock.post(
      `path:/api/field/${fieldId}/rescan_values`,
      {},
      { name: routeName(`field-${fieldId}-rescan-values`) },
    );
  });

  fetchMock.post(
    "path:/api/dataset",
    (call) => {
      const request = toDatasetRequest(parseRequestBody(call));
      const fieldIds = getQueriedFieldIds(request);
      const cols: DatasetColumn[] = fieldIds.map(getField).map((field) =>
        createMockColumn({
          id: getFieldId(field),
          table_id: Number(field.table_id),
          name: field.name,
          display_name: field.display_name,
          base_type: field.base_type,
          effective_type: field.effective_type,
          semantic_type: field.semantic_type,
          visibility_type: field.visibility_type,
          description: field.description,
          source: "fields",
          field_ref: ["field", getFieldId(field), null],
        }),
      );
      const rowCount = isEmpty
        ? 0
        : Math.max(
            0,
            ...fieldIds.map((fieldId) => columnValues[fieldId]?.length ?? 0),
          );
      const rowsInPkOrder = Array.from({ length: rowCount }, (_, index) =>
        fieldIds.map((fieldId) => columnValues[fieldId]?.[index] ?? null),
      );
      const isDescending = request.orderBy.some(
        ({ direction }) => direction === "desc",
      );
      const rows = isDescending ? rowsInPkOrder.reverse() : rowsInPkOrder;
      return {
        status: "completed",
        row_count: rows.length,
        data: { cols, rows, rows_truncated: 0 },
      };
    },
    { name: routeName("dataset") },
  );

  function getDatabase(): Database {
    return {
      ...database,
      tables: tables.map((table) => ({ ...table, fields: undefined })),
    };
  }

  return { getField };
}

const routeName = (name: string) => `${ROUTE_PREFIX}-${name}`;

const countRouteCalls = (name: string) =>
  fetchMock.callHistory.calls(routeName(name)).length;

/** The PUT bodies that the data model store got for the field, in order. */
export function getDataModelFieldUpdateRequests(fieldId: FieldId): unknown[] {
  return getRouteRequestBodies(routeName(`field-${fieldId}-put`));
}

/** The PUT bodies that the data model store got for the table, in order. */
export function getDataModelTableUpdateRequests(tableId: TableId): unknown[] {
  return getRouteRequestBodies(routeName(`table-${tableId}-put`));
}

export function countDataModelFieldValuesRequests(fieldId: FieldId): number {
  return countRouteCalls(`field-${fieldId}-values`);
}

export function countDataModelDiscardFieldValuesRequests(
  fieldId: FieldId,
): number {
  return countRouteCalls(`field-${fieldId}-discard-values`);
}

/** The preview queries that the data model store got, in order. */
export function getDataModelDatasetRequests(): DataModelDatasetRequest[] {
  return getRouteRequestBodies(routeName("dataset")).map(toDatasetRequest);
}

function getFieldId(field: Field): FieldId {
  return Number(field.id);
}

function hasCustomMapping(field: Field) {
  return field.dimensions?.some((dimension) => dimension.type === "internal");
}

/**
 * The field positions that the backend computes for a field order. "smart"
 * stands in for the backend heuristic (warehouse_schema_rest table_test
 * `field-ordering-test`): the primary key, the other fields, then the foreign
 * keys, each group in database order.
 */
function getFieldsInOrder(
  fieldsInDatabaseOrder: Field[],
  fieldOrder: TableFieldOrder,
) {
  switch (fieldOrder) {
    case "alphabetical":
      return _.sortBy(fieldsInDatabaseOrder, (field) => field.name);
    case "smart":
      return _.sortBy(fieldsInDatabaseOrder, (field) => {
        if (field.semantic_type === "type/PK") {
          return 0;
        }
        return field.semantic_type === "type/FK" ? 2 : 1;
      });
    case "custom":
      return _.sortBy(fieldsInDatabaseOrder, (field) => field.position);
    case "database":
      return fieldsInDatabaseOrder;
  }
}

const TABLE_FIELD_ORDERS: TableFieldOrder[] = [
  "database",
  "alphabetical",
  "custom",
  "smart",
];

function isTableFieldOrder(value: unknown): value is TableFieldOrder {
  return TABLE_FIELD_ORDERS.some((fieldOrder) => fieldOrder === value);
}

function toDatasetRequest(body: unknown): DataModelDatasetRequest {
  return {
    body,
    sourceTableId: getSourceTableId(body),
    fieldIds: getFieldsClauseIds(body),
    orderBy: getOrderBy(body),
    limit: getLimit(body),
  };
}

function getFieldsClauseIds(body: unknown): FieldId[] {
  const fieldsClause = JSON.stringify(body).match(/"fields":\[(.*?)\]\]/);
  if (!fieldsClause) {
    return [];
  }
  return Array.from(fieldsClause[1].matchAll(/\{[^}]*\},(\d+)/g)).map((match) =>
    Number(match[1]),
  );
}

function getSourceTableId(body: unknown): TableId | undefined {
  const match = JSON.stringify(body).match(/"source-table":(\d+)/);
  return match ? Number(match[1]) : undefined;
}

function getLimit(body: unknown): number | undefined {
  const match = JSON.stringify(body).match(/"limit":(\d+)/);
  return match ? Number(match[1]) : undefined;
}

function getOrderBy(body: unknown): DataModelDatasetRequest["orderBy"] {
  const orderBy = JSON.stringify(body).match(/"order-by":\[(.*?)\]\]\]/);
  if (!orderBy) {
    return [];
  }
  return Array.from(
    orderBy[1].matchAll(/"(asc|desc)",\{[^}]*\},\["field",\{[^}]*\},(\d+)/g),
  ).map((match) => ({
    direction: match[1] === "desc" ? "desc" : "asc",
    fieldId: Number(match[2]),
  }));
}
