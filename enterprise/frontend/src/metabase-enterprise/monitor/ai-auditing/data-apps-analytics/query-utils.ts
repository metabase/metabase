import type { DateFilterValue } from "metabase/querying/common/types";
import {
  applyDateFilter,
  applyIdFilter,
  breakoutByColumn,
  findColumn,
  joinGroupMembers,
} from "metabase-enterprise/monitor/query-utils";
import * as Lib from "metabase-lib";
import type {
  RowValue,
  SortDirection,
  SortingOptions,
} from "metabase-types/api";

// Previews record `data-app-preview` and are left out: that's the author trying the app.
const DATA_APP_EMBEDDING_CLIENT = "data-app";

// Not the view log: that one only mirrors question reads, while the query log has action runs too.
export const DATA_APP_LOG_VIEW = "v_query_log";

export const DATA_APP_LOG_ID_COLUMN = "entity_id";

const TIMESTAMP_COLUMN = "started_at";

// The wide query sits late so it doesn't push the rest out of sight.
export const DATA_APP_LOG_COLUMNS = [
  "started_at",
  "embedding_client_identifier",
  "user_id",
  "tenant_id",
  // Shown as the entity type, which is read from this and `database_id`.
  "action_id",
  "card_qualified_id",
  "action_qualified_id",
  "running_time_seconds",
  "result_rows",
  "database_qualified_id",
  "query",
  "metabase_version",
  "user_agent",
  "sanitized_user_agent",
  "ip_address",
  "error",
] as const;

export type DataAppLogColumn = (typeof DATA_APP_LOG_COLUMNS)[number];

const PII_COLUMNS: ReadonlySet<DataAppLogColumn> = new Set([
  "user_agent",
  "sanitized_user_agent",
  "ip_address",
]);

export type DataAppLogColumnOpts = {
  hasPii: boolean;
  hasTenants: boolean;
};

export function dataAppLogColumnKeys({
  hasPii,
  hasTenants,
}: DataAppLogColumnOpts): DataAppLogColumn[] {
  return DATA_APP_LOG_COLUMNS.filter(
    (column) =>
      (hasPii || !PII_COLUMNS.has(column)) &&
      (hasTenants || column !== "tenant_id"),
  );
}

export const DEFAULT_SORTING: SortingOptions<DataAppLogColumn> = {
  sort_column: TIMESTAMP_COLUMN,
  sort_direction: "desc",
};

export const DATA_APP_ENTITY_TYPES = [
  "question",
  "action",
  "http-action",
] as const;

export type DataAppEntityType = (typeof DATA_APP_ENTITY_TYPES)[number];

const ENTITY_TYPE_COLUMNS = ["action_id", "database_id"] as const;

type EntityTypeColumn = (typeof ENTITY_TYPE_COLUMNS)[number];

type NullFilterOperator = "is-null" | "not-null";

// Only an action run records an action. An HTTP action calls a service, not a database, so its runs
// are the only action runs without one.
const ENTITY_TYPE_FILTERS: Record<
  DataAppEntityType,
  Partial<Record<EntityTypeColumn, NullFilterOperator>>
> = {
  question: { action_id: "is-null" },
  action: { action_id: "not-null", database_id: "not-null" },
  "http-action": { action_id: "not-null", database_id: "is-null" },
};

/** The entity type whose filter the record matches. */
export function getDataAppEntityType(
  record: Partial<Record<EntityTypeColumn, RowValue>>,
): DataAppEntityType | undefined {
  return DATA_APP_ENTITY_TYPES.find((entityType) =>
    ENTITY_TYPE_COLUMNS.every((column) => {
      const operator = ENTITY_TYPE_FILTERS[entityType][column];
      const isNull = (record[column] ?? null) === null;
      return operator === undefined || isNull === (operator === "is-null");
    }),
  );
}

export type DataAppLogField = DataAppLogColumn | EntityTypeColumn;

/** The fields the log's rows hold: the shown columns, and the ones the entity type is read from. */
export function dataAppLogFieldKeys(
  opts: DataAppLogColumnOpts,
): DataAppLogField[] {
  return [...new Set([...dataAppLogColumnKeys(opts), ...ENTITY_TYPE_COLUMNS])];
}

export function parseDataAppEntityType(
  value: unknown,
): DataAppEntityType | null {
  return DATA_APP_ENTITY_TYPES.find((type) => type === value) ?? null;
}

export type DataAppLogFilters = {
  dateFilter: DateFilterValue;
  userId?: number;
  groupId?: number;
  tenantId?: number;
  /** The data app's slug. */
  dataAppName?: string;
  entityType?: DataAppEntityType;
};

export type AuditTable = Lib.TableMetadata | Lib.CardMetadata;

type DataAppLogSource = {
  provider: Lib.MetadataProvider;
  table: AuditTable;
};

/** The group members view, joined in to scope the log to a group. */
type GroupMembersSource = {
  groupMembersTable: AuditTable;
};

const DATA_APP_LOG_FILTER_COLUMNS = [
  "embedding_client",
  "embedding_client_identifier",
  ...ENTITY_TYPE_COLUMNS,
  TIMESTAMP_COLUMN,
  "user_id",
  "tenant_id",
];

export function getMissingDataAppLogColumns({
  provider,
  table,
}: DataAppLogSource): string[] {
  const query = Lib.queryFromTableOrCardMetadata(provider, table);
  return DATA_APP_LOG_FILTER_COLUMNS.filter(
    (name) => findColumn(query, name, Lib.filterableColumns) === undefined,
  );
}

// Throws instead of skipping the filter: without it the log would show records it should leave out.
function findFilterColumn(
  query: Lib.Query,
  columnName: string,
): Lib.ColumnMetadata {
  const column = findColumn(query, columnName, Lib.filterableColumns);
  if (column === undefined) {
    throw new Error(`The query log has no ${columnName} column`);
  }
  return column;
}

function applyStringFilter(
  query: Lib.Query,
  columnName: string,
  values: string[],
): Lib.Query {
  const column = findFilterColumn(query, columnName);
  return Lib.filter(
    query,
    0,
    Lib.stringFilterClause({ operator: "=", column, values, options: {} }),
  );
}

export function scopeToDataApps(query: Lib.Query): Lib.Query {
  return applyStringFilter(query, "embedding_client", [
    DATA_APP_EMBEDDING_CLIENT,
  ]);
}

function applyEntityTypeFilter(
  query: Lib.Query,
  entityType: DataAppEntityType | undefined,
): Lib.Query {
  if (entityType === undefined) {
    return query;
  }
  return ENTITY_TYPE_COLUMNS.reduce((filteredQuery, columnName) => {
    const operator = ENTITY_TYPE_FILTERS[entityType][columnName];
    if (operator === undefined) {
      return filteredQuery;
    }
    const column = findFilterColumn(filteredQuery, columnName);
    return Lib.filter(
      filteredQuery,
      0,
      Lib.defaultFilterClause({ operator, column }),
    );
  }, query);
}

function orderByColumn(
  query: Lib.Query,
  columnName: string,
  direction: SortDirection,
): Lib.Query {
  const column = findColumn(query, columnName, Lib.orderableColumns);
  return column ? Lib.orderBy(query, 0, column, direction) : query;
}

function applyNumberFilter(
  query: Lib.Query,
  columnName: string,
  value: number | undefined,
): Lib.Query {
  if (value === undefined) {
    return query;
  }
  const column = findFilterColumn(query, columnName);
  return Lib.filter(
    query,
    0,
    Lib.numberFilterClause({ operator: "=", column, values: [value] }),
  );
}

function buildBaseQuery({
  provider,
  table,
  dateFilter,
  userId,
  tenantId,
  dataAppName,
  entityType,
}: DataAppLogSource & Omit<DataAppLogFilters, "groupId">): Lib.Query {
  let query = Lib.queryFromTableOrCardMetadata(provider, table);
  query = scopeToDataApps(query);
  query = applyDateFilter(query, dateFilter, TIMESTAMP_COLUMN);
  query = applyIdFilter(query, "user_id", userId);
  query = applyNumberFilter(query, "tenant_id", tenantId);
  query =
    dataAppName === undefined
      ? query
      : applyStringFilter(query, "embedding_client_identifier", [dataAppName]);
  query = applyEntityTypeFilter(query, entityType);
  return query;
}

/** The slugs of the data apps with activity in the date range, removed apps included. */
export function buildLoggedDataAppsQuery({
  provider,
  table,
  dateFilter,
}: DataAppLogSource & Pick<DataAppLogFilters, "dateFilter">): Lib.Query {
  return breakoutByColumn(
    buildBaseQuery({ provider, table, dateFilter }),
    "embedding_client_identifier",
  );
}

type FilteredQueryOpts = DataAppLogSource &
  GroupMembersSource &
  DataAppLogFilters;

function buildFilteredQuery({
  groupMembersTable,
  groupId,
  ...opts
}: FilteredQueryOpts): Lib.Query {
  const query = buildBaseQuery(opts);
  return groupId === undefined
    ? query
    : applyNumberFilter(
        joinGroupMembers(query, groupMembersTable),
        "group_id",
        groupId,
      );
}

export function buildDataAppLogCountQuery(opts: FilteredQueryOpts): Lib.Query {
  return Lib.aggregateByCount(buildFilteredQuery(opts), 0);
}

type RowsQueryOpts = FilteredQueryOpts &
  DataAppLogColumnOpts & {
    sorting: SortingOptions<DataAppLogColumn>;
  };

export function buildDataAppLogRowsQuery({
  sorting,
  hasPii,
  hasTenants,
  ...opts
}: RowsQueryOpts): Lib.Query {
  let query = buildFilteredQuery(opts);
  query = orderByColumn(query, sorting.sort_column, sorting.sort_direction);
  // Breaks ties, so pages can't skip or repeat rows.
  query = orderByColumn(query, DATA_APP_LOG_ID_COLUMN, "desc");
  const fields = [
    ...dataAppLogFieldKeys({ hasPii, hasTenants }),
    DATA_APP_LOG_ID_COLUMN,
  ]
    .map((name) => findColumn(query, name, Lib.fieldableColumns))
    .filter((column): column is Lib.ColumnMetadata => column !== undefined);
  return Lib.withFields(query, 0, fields);
}
