import { match } from "ts-pattern";

import * as Lib from "metabase-lib";
import type { TableId } from "metabase-types/api";

import type { CompilerItem, GroupBy } from "./request";

export const STAGE_INDEX = -1;
const EXPRESSION_NAME = "Formula";

/** Creates a query of all rows of the table. */
export function createTableQuery(
  provider: Lib.MetadataProvider,
  tableId: TableId,
): Lib.Query {
  const table = Lib.tableOrCardMetadata(provider, tableId);
  if (table == null) {
    throw new Error(`The metadata has no table ${tableId}`);
  }
  return Lib.queryFromTableOrCardMetadata(provider, table);
}

/**
 * Adds the formula to a table query, so that the rows show what the formula does:
 * - an aggregation is grouped and sorted by the `group_by` column
 * - a custom column is next to the primary key
 * - a filter keeps the primary keys of the rows that match
 */
export function createProbeQuery(
  tableQuery: Lib.Query,
  item: CompilerItem,
  clause: Lib.ExpressionClause,
): Lib.Query {
  return match(item)
    .with({ mode: "aggregation" }, ({ group_by }) =>
      groupAndSort(Lib.aggregate(tableQuery, STAGE_INDEX, clause), group_by),
    )
    .with({ mode: "expression" }, () =>
      Lib.expression(
        selectPrimaryKey(tableQuery),
        STAGE_INDEX,
        EXPRESSION_NAME,
        clause,
      ),
    )
    .with({ mode: "filter" }, () =>
      Lib.filter(selectPrimaryKey(tableQuery), STAGE_INDEX, clause),
    )
    .exhaustive();
}

function selectPrimaryKey(query: Lib.Query): Lib.Query {
  const primaryKey = Lib.fieldableColumns(query, STAGE_INDEX).filter(
    Lib.isPrimaryKey,
  );
  if (primaryKey.length === 0) {
    throw new Error("The table has no primary key");
  }
  return Lib.withFields(query, STAGE_INDEX, primaryKey);
}

function groupAndSort(query: Lib.Query, groupBy: GroupBy): Lib.Query {
  const column = Lib.breakoutableColumns(query, STAGE_INDEX).find(
    (column) =>
      Lib.displayInfo(query, STAGE_INDEX, column).longDisplayName ===
      groupBy.column,
  );
  if (column == null) {
    throw new Error(`Unknown group_by column: ${groupBy.column}`);
  }
  const bucket = Lib.availableTemporalBuckets(query, STAGE_INDEX, column).find(
    (bucket) =>
      Lib.displayInfo(query, STAGE_INDEX, bucket).shortName === groupBy.unit,
  );
  if (bucket == null) {
    throw new Error(`Unknown group_by unit: ${groupBy.unit}`);
  }
  const groupedQuery = Lib.breakout(
    query,
    STAGE_INDEX,
    Lib.withTemporalBucket(column, bucket),
  );
  // the aggregation is orderable too
  const groupColumn = Lib.orderableColumns(groupedQuery, STAGE_INDEX).find(
    (column) =>
      Lib.displayInfo(groupedQuery, STAGE_INDEX, column).isBreakout === true,
  );
  if (groupColumn == null) {
    throw new Error(`Can't sort by the group_by column: ${groupBy.column}`);
  }
  return Lib.orderBy(groupedQuery, STAGE_INDEX, groupColumn);
}
