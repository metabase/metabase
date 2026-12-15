import { c } from "ttag";

import {
  type EditableRoleKey,
  getColumnRoleLabel,
} from "metabase/product-analytics-core";
import { getDateFilterClause } from "metabase/querying/filters/utils/dates";
import * as Lib from "metabase-lib";
import type { ProductAnalyticsKind } from "metabase-types/api";

import { getAnalysisConfig } from "./analyses/config";
import type { AnalysisSettingsByKind } from "./analyses/types";
import { findColumnByUniqueKey } from "./columns";
import { parseDateRange } from "./date-range";

type AnalysisStateOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  settings: AnalysisSettingsByKind[K];
  baseQuery: Lib.Query;
};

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
// (`date-range-filter` in `metabase.queries-rest.api.card`), so keep the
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
 * What the planner builds the analysis's query from. Throws when the query
 * lacks a role column, or the date range isn't one the date picker can
 * produce.
 */
export function getAnalysisState<K extends ProductAnalyticsKind>({
  kind,
  settings,
  baseQuery,
}: AnalysisStateOptions<K>): Lib.AnalysisStateByKind[K] {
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
  return getAnalysisConfig(kind).getPlannerState(settings, {
    base_query: baseQuery,
    date_range: getDateRangeFilter(timestampColumn, settings.date_range),
    "columns.person": Lib.columnUniqueKey(personColumn),
    "columns.timestamp": Lib.columnUniqueKey(timestampColumn),
    granularity: settings.granularity,
    drill: settings.drill,
  });
}
