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
 * Leaves what defines the rows of the stage: drops the later stages, the
 * sort, the limit and the summary
 */
export const getStatsBaseQuery = (
  query: Lib.Query,
  stageIndex: number,
): Lib.Query => {
  const stageQuery = dropStagesAfter(query, stageIndex);
  return removeSummary(
    Lib.limit(Lib.removeOrderBys(stageQuery, stageIndex), stageIndex, null),
    stageIndex,
  );
};

export const getValueCountsQuery = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
): Lib.Query | null => {
  const baseQuery = getStatsBaseQuery(query, stageIndex);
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
