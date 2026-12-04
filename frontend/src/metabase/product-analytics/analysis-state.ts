import { getColumnRoleValue } from "metabase/product-analytics-core";
import { getDateFilterClause } from "metabase/querying/filters/utils/dates";
import * as Lib from "metabase-lib";
import type {
  EventTableColumnRole,
  ProductAnalysis,
  ProductAnalyticsKind,
  Table,
} from "metabase-types/api";

import type { AnalysisSettingsByKind } from "./analyses/types";
import { findReturnedColumn } from "./columns";
import { parseDateRange } from "./date-range";
import { readEventDefinition } from "./event-definition";

/** The `Lib.columnUniqueKey` of the column for each role. */
export type RoleColumnKeys = Pick<
  ProductAnalysis,
  "columns.person" | "columns.timestamp"
>;

type AnalysisStateOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  settings: AnalysisSettingsByKind[K];
  table: Table;
  baseQuery: Lib.Query;
  /** A saved analysis's role columns. Without them, the table's roles. */
  roleColumnKeys?: RoleColumnKeys;
};

const STAGE_INDEX = -1;

function getRoleColumn(
  query: Lib.Query,
  table: Table,
  role: EventTableColumnRole,
  savedKey: string | undefined,
): Lib.ColumnMetadata {
  const columnName = getColumnRoleValue(table, role);
  const column =
    savedKey !== undefined
      ? Lib.returnedColumns(query, STAGE_INDEX).find(
          (column) => Lib.columnUniqueKey(column) === savedKey,
        )
      : columnName !== null
        ? findReturnedColumn(query, columnName)
        : undefined;
  if (column === undefined) {
    throw new Error(`No ${role} column in table ${table.id}`);
  }
  return column;
}

// A stopgap until the planner can parse date strings in cljc: the server
// builds the same filter when it compiles a saved analysis
// (`filter-to-date-range` in `metabase.queries-rest.api.card`), so keep the
// two in sync.
function getDateRangeFilter(
  column: Lib.ColumnMetadata,
  dateRange: string,
): Lib.ExpressionClause {
  const value = parseDateRange(dateRange);
  if (value === undefined) {
    throw new Error(`Invalid date range ${dateRange}`);
  }
  return getDateFilterClause(column, value);
}

/**
 * What the planner builds the analysis's query from: the base query, filtered
 * to the date range. Throws when the query lacks a column for a required
 * role, or the date range isn't one the date picker can produce.
 */
export function getAnalysisState<K extends ProductAnalyticsKind>({
  kind,
  settings,
  table,
  baseQuery,
  roleColumnKeys,
}: AnalysisStateOptions<K>): Lib.AnalysisState {
  const timestampColumn = getRoleColumn(
    baseQuery,
    table,
    "timestamp",
    roleColumnKeys?.["columns.timestamp"],
  );
  const personColumn = getRoleColumn(
    baseQuery,
    table,
    "person",
    roleColumnKeys?.["columns.person"],
  );
  return {
    kind,
    base_query: Lib.filter(
      baseQuery,
      STAGE_INDEX,
      getDateRangeFilter(timestampColumn, settings.date_range),
    ),
    "columns.person": Lib.columnUniqueKey(personColumn),
    "columns.timestamp": Lib.columnUniqueKey(timestampColumn),
    granularity: settings.granularity,
    breakout:
      settings.breakout !== null
        ? Lib.fromJsBreakoutClause(settings.breakout)
        : null,
    drill: settings.drill,
    "habit.active": readEventDefinition(settings["habit.active"]),
    "habit.values": settings["habit.values"],
  };
}
