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
 * of `Sum([Total]) / Count()`, named by their formula, then the summaries. Null without
 * summaries.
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

  const partClauses = getAggregationParts(
    query,
    stageIndex,
    summaries,
    printExpressionParts,
  );
  const previewQuery = Lib.limit(
    partClauses.reduce(
      (query, partClause) => Lib.aggregate(query, stageIndex, partClause),
      query,
    ),
    stageIndex,
    PREVIEW_ROWS_LIMIT,
  );
  const [summaryColumns, partColumns] = splitAt(
    Lib.aggregations(previewQuery, stageIndex).map((aggregation) =>
      Lib.aggregationColumn(previewQuery, stageIndex, aggregation),
    ),
    summaries.length,
  );
  const groupColumns = Lib.returnedColumns(previewQuery, stageIndex).filter(
    (column) =>
      !Lib.displayInfo(previewQuery, stageIndex, column).isAggregation,
  );

  return {
    query: previewQuery,
    stageIndex,
    inputColumns: [...groupColumns, ...partColumns],
    calculatedColumns: summaryColumns,
  };
}

/**
 * The aggregations inside the summaries, as clauses named by their formula, in the order
 * they first appear. A summary that is a single aggregation or a metric has none, and the
 * same formula in two places shows once.
 */
function getAggregationParts(
  query: Lib.Query,
  stageIndex: number,
  summaries: Lib.AggregationClause[],
  printExpressionParts: ExpressionPartsPrinter,
) {
  const partsByFormula = new Map<string, Lib.ExpressionParts>();
  summaries.forEach((summary) => {
    const root = Lib.expressionParts(query, stageIndex, summary);
    if (isAggregationParts(root)) {
      return;
    }
    findAggregationParts(root).forEach((parts) => {
      const formula = printExpressionParts(parts, {
        query,
        stageIndex,
        printWidth: Infinity,
      }).trim();
      if (!partsByFormula.has(formula)) {
        partsByFormula.set(formula, parts);
      }
    });
  });
  return [...partsByFormula].map(([formula, parts]) =>
    Lib.withExpressionName(Lib.expressionClause(parts), formula),
  );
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

function splitAt<T>(items: T[], index: number): [T[], T[]] {
  return [items.slice(0, index), items.slice(index)];
}
