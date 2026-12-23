import type { ExpressionPartsPrinter } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import { isObject } from "metabase-types/guards";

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
 * The aggregations inside the summaries keep the names that Lib gives them, and only their
 * headers show their formulas, because a formula such as `Sum([Total] * 1.5)` can be
 * unsafe as a column alias, for example as a MongoDB group key.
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
      (queryWithParts, { clause }) =>
        Lib.aggregate(queryWithParts, stageIndex, clause),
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
    parts.map(({ expressionParts }) =>
      printExpressionParts(expressionParts, {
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
 * is a single aggregation or a metric has none, and an aggregation that several summaries
 * share shows once.
 */
function getAggregationParts(
  query: Lib.Query,
  stageIndex: number,
  summaries: Lib.AggregationClause[],
) {
  const keys = new Set<string>();
  return summaries.flatMap((summary) => {
    const root = Lib.expressionParts(query, stageIndex, summary);
    if (isAggregationParts(root)) {
      return [];
    }
    return findAggregationParts(root).flatMap((expressionParts) => {
      const key = getAggregationKey(query, stageIndex, expressionParts);
      if (key !== null) {
        if (keys.has(key)) {
          return [];
        }
        keys.add(key);
      }
      return [
        { expressionParts, clause: Lib.expressionClause(expressionParts) },
      ];
    });
  });
}

/**
 * Equal for aggregations with the same operators, options, values and column refs,
 * including join aliases, so different columns with the same name stay apart. Type
 * information doesn't count.
 *
 * Null for an aggregation that reads a segment, metric or measure, which shows on its own,
 * because only their names identify them here.
 */
function getAggregationKey(
  query: Lib.Query,
  stageIndex: number,
  expressionParts: Lib.ExpressionParts,
) {
  let isComparable = true;
  const getNodeKey = (
    node: Lib.ExpressionParts | Lib.ExpressionArg,
  ): unknown => {
    if (Lib.isExpressionParts(node)) {
      return [
        node.operator,
        getOptionsKey(node.options),
        node.args.map(getNodeKey),
      ];
    }
    if (Lib.isColumnMetadata(node)) {
      const [type, id, options] = Lib.legacyRef(query, stageIndex, node);
      return [type, id, isObject(options) ? getOptionsKey(options) : options];
    }
    const isOpaqueReference =
      Lib.isSegmentMetadata(node) ||
      Lib.isMetricMetadata(node) ||
      Lib.isMeasureMetadata(node);
    if (isOpaqueReference) {
      isComparable = false;
      return null;
    }
    // JSON has no big integers
    return typeof node === "bigint" ? { bigint: String(node) } : node;
  };
  const key = JSON.stringify(getNodeKey(expressionParts));
  return isComparable ? key : null;
}

function getOptionsKey(options: Readonly<Record<string, unknown>>) {
  return Object.entries(options)
    .filter(([key]) => key !== "base-type" && key !== "effective-type")
    .sort(([a], [b]) => a.localeCompare(b));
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
export function getUniqueTitles(titles: string[]) {
  const counts = new Map<string, number>();
  return titles.map((title) => {
    const count = (counts.get(title) ?? 0) + 1;
    counts.set(title, count);
    return count === 1 ? title : `${title} (${count})`;
  });
}
