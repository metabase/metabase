import * as Lib from "metabase-lib";
import type { RowValue } from "metabase-types/api";

const dropStagesAfter = (query: Lib.Query, stageIndex: number): Lib.Query =>
  Lib.stageCount(query) > stageIndex + 1
    ? dropStagesAfter(Lib.dropStage(query), stageIndex)
    : query;

const removeSummary = (query: Lib.Query, stageIndex: number) =>
  [
    ...Lib.breakouts(query, stageIndex),
    ...Lib.aggregations(query, stageIndex),
  ].reduce(
    (query, clause) => Lib.removeClause(query, stageIndex, clause),
    query,
  );

/**
 * Leaves what defines the rows that stats are computed from. The comments
 * show what is left after each step, when the `source` filter is edited in
 *
 *   SELECT * FROM (
 *     SELECT month, count(*) FROM orders
 *     WHERE total > 10 AND source = 'Google'
 *     GROUP BY month ORDER BY month LIMIT 100
 *   ) WHERE count > 5
 */
export const getStatsBaseQuery = (
  query: Lib.Query,
  stageIndex: number,
  editedFilter?: Lib.FilterClause,
): Lib.Query => {
  // the edited filter must not narrow its own stats:
  //   SELECT * FROM (
  //     SELECT month, count(*) FROM orders
  //     WHERE total > 10
  //     GROUP BY month ORDER BY month LIMIT 100
  //   ) WHERE count > 5
  const filteredQuery = editedFilter
    ? Lib.removeClause(query, stageIndex, editedFilter)
    : query;
  // later stages work on the result of this one, not on its rows:
  //   SELECT month, count(*) FROM orders
  //   WHERE total > 10
  //   GROUP BY month ORDER BY month LIMIT 100
  const stageQuery = dropStagesAfter(filteredQuery, stageIndex);
  // the sort, the limit and the summary only shape the result:
  //   SELECT * FROM orders WHERE total > 10
  return removeSummary(
    Lib.limit(Lib.removeOrderBys(stageQuery, stageIndex), stageIndex, null),
    stageIndex,
  );
};

export const getValueCountsQuery = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
  editedFilter?: Lib.FilterClause,
): Lib.Query | null => {
  const baseQuery = getStatsBaseQuery(query, stageIndex, editedFilter);
  // `column` belongs to the user's query: find the same column among the
  // ones the new query can group by
  const breakoutColumn = Lib.findMatchingColumn(
    baseQuery,
    stageIndex,
    column,
    Lib.breakoutableColumns(baseQuery, stageIndex),
  );
  // SELECT source, count(*) FROM orders WHERE total > 10 GROUP BY source
  return breakoutColumn
    ? Lib.aggregateByCount(
        Lib.breakout(baseQuery, stageIndex, breakoutColumn),
        stageIndex,
      )
    : null;
};

export const parseValueCounts = (
  rows: RowValue[][],
): Map<string, number> | null => {
  const counts = new Map(
    rows.flatMap(([value, count]): [string, number][] =>
      value !== null && value !== undefined && typeof count === "number"
        ? [[String(value), count]]
        : [],
    ),
  );
  const hasRepeatedValues = Math.max(...counts.values()) > 1;
  return hasRepeatedValues ? counts : null;
};
