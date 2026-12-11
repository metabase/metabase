import { c } from "ttag";

import {
  type EditableRoleKey,
  getColumnRoleLabel,
} from "metabase/product-analytics-core";
import { getDateFilterClause } from "metabase/querying/filters/utils/dates";
import * as Lib from "metabase-lib";
import type { ProductAnalyticsKind } from "metabase-types/api";

import type { AnalysisSettingsByKind } from "./analyses/types";
import { findColumnByUniqueKey } from "./columns";
import { parseDateRange } from "./date-range";
import { readEventDefinition } from "./event-definition";

type AnalysisStateOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  settings: AnalysisSettingsByKind[K];
  baseQuery: Lib.Query;
};

const STAGE_INDEX = -1;

function getRoleColumn(
  query: Lib.Query,
  roleKey: EditableRoleKey,
  columnKey: Lib.ColumnUniqueKey,
): Lib.ColumnMetadata {
  const column = findColumnByUniqueKey(query, columnKey);
  if (column === undefined) {
    const role = getColumnRoleLabel(roleKey);
    throw new Error(
      c("{0} is a column role, like Person or Event time")
        .t`Couldn't find the ${role} column`,
    );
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
 * to the date range. Throws when the query lacks a role column, or the date
 * range isn't one the date picker can produce.
 */
export function getAnalysisState<K extends ProductAnalyticsKind>({
  kind,
  settings,
  baseQuery,
}: AnalysisStateOptions<K>): Lib.AnalysisState {
  const timestampColumn = getRoleColumn(
    baseQuery,
    "columns.timestamp",
    settings["columns.timestamp"],
  );
  const personColumn = getRoleColumn(
    baseQuery,
    "columns.person",
    settings["columns.person"],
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
