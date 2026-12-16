import type { ExpressionPartsPrinter } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import type { ColumnPreviewSpec } from "./types";

const AGGREGATION_OPERATORS = new Set<string>(
  Object.keys(Lib.AGGREGATION_FUNCTIONS).filter(
    (name) => !(name in Lib.EXPRESSION_FUNCTIONS),
  ),
);

/**
 * The query that previews the summaries of a stage for its first 10 groups. It returns the
 * groupings and the aggregations that the summaries combine, such as the sum and the count
 * of `Sum([Total]) / Count()`, then the summaries. Null without summaries.
 *
 * The aggregations inside the summaries keep the names that Lib gives them, which every
 * driver accepts, and their headers show their formulas.
 *
 * `query` must end at the stage's summaries, as the step preview query does, so that
 * earlier stages, joins, filters and groupings apply.
 */
export function getSummaryPreview(
  query: Lib.Query,
  stageIndex: number,
  printExpressionParts: ExpressionPartsPrinter,
): ColumnPreviewSpec | null {
  const summaries = Lib.aggregations(query, stageIndex);
  if (summaries.length === 0) {
    return null;
  }

  const parts = getAggregationParts(query, stageIndex, summaries);
  const previewQuery = Lib.limit(
    parts.reduce(
      (query, part) =>
        Lib.aggregate(query, stageIndex, Lib.expressionClause(part)),
      query,
    ),
    stageIndex,
    PREVIEW_ROWS_LIMIT,
  );
  const aggregationColumns = Lib.aggregations(previewQuery, stageIndex).map(
    (aggregation) =>
      Lib.aggregationColumn(previewQuery, stageIndex, aggregation),
  );
  const summaryColumns = aggregationColumns.slice(0, summaries.length);
  const partColumns = aggregationColumns.slice(summaries.length);
  const groupColumns = Lib.returnedColumns(previewQuery, stageIndex).filter(
    (column) =>
      !Lib.displayInfo(previewQuery, stageIndex, column).isAggregation,
  );
  const partTitles = getUniqueTitles(
    parts.map((part) =>
      printExpressionParts(part, {
        query,
        stageIndex,
        printWidth: Infinity,
      }).trim(),
    ),
  );

  return {
    type: "summary",
    query: previewQuery,
    stageIndex,
    inputColumns: [...groupColumns, ...partColumns],
    calculatedColumns: summaryColumns,
    columnTitles: new Map(
      partColumns.map((column, index) => [column, partTitles[index]]),
    ),
  };
}

/**
 * The aggregations inside the summaries, in the order they first appear. A summary that
 * is a single aggregation or a metric has none, and the same aggregation of the same
 * column shows once.
 */
function getAggregationParts(
  query: Lib.Query,
  stageIndex: number,
  summaries: Lib.AggregationClause[],
) {
  const partsByKey = new Map<string, Lib.ExpressionParts>();
  summaries.forEach((summary) => {
    const root = Lib.expressionParts(query, stageIndex, summary);
    if (isAggregationParts(root)) {
      return;
    }
    findAggregationParts(root).forEach((parts) => {
      const key = getAggregationKey(query, stageIndex, parts);
      if (!partsByKey.has(key)) {
        partsByKey.set(key, parts);
      }
    });
  });
  return [...partsByKey.values()];
}

/**
 * The same for aggregations with the same operators, values and column refs, including
 * their joins and options. Different columns with the same name differ.
 */
function getAggregationKey(
  query: Lib.Query,
  stageIndex: number,
  parts: Lib.ExpressionParts,
) {
  const queryWithPart = Lib.aggregate(
    query,
    stageIndex,
    Lib.expressionClause(parts),
  );
  return JSON.stringify(Lib.canonicalizeLibUuids(Lib.toJsQuery(queryWithPart)));
}

function findAggregationParts(
  node: Lib.ExpressionParts | Lib.ExpressionArg,
): Lib.ExpressionParts[] {
  if (!Lib.isExpressionParts(node)) {
    return [];
  }
  if (isAggregationParts(node)) {
    return [node];
  }
  return node.args.flatMap(findAggregationParts);
}

function isAggregationParts(node: Lib.ExpressionParts | Lib.ExpressionArg) {
  return (
    Lib.isExpressionParts(node) && AGGREGATION_OPERATORS.has(node.operator)
  );
}

/** Numbers the second and later uses of a title, such as `Sum([Amount]) (2)`. */
function getUniqueTitles(titles: string[]) {
  const counts = new Map<string, number>();
  return titles.map((title) => {
    const count = (counts.get(title) ?? 0) + 1;
    counts.set(title, count);
    return count === 1 ? title : `${title} (${count})`;
  });
}
