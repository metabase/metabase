import { isExpressionAggregation } from "metabase/querying/common/components/AggregationPicker";
import * as Lib from "metabase-lib";

/** A summary that the step's inline editor opens, in place of its popover. */
export function isInlineAggregation(
  query: Lib.Query,
  stageIndex: number,
  aggregation: Lib.AggregationClause,
): boolean {
  if (isSavedAggregationReference(query, stageIndex, aggregation)) {
    return false;
  }
  const operators = Lib.selectedAggregationOperators(
    Lib.availableAggregationOperators(query, stageIndex),
    aggregation,
  );
  return isExpressionAggregation(query, stageIndex, aggregation, operators);
}

/**
 * A saved metric or measure on its own, which its picker in the popover edits. For such
 * a clause, `Lib.expressionParts` returns the metadata itself, which its type doesn't show.
 */
function isSavedAggregationReference(
  query: Lib.Query,
  stageIndex: number,
  aggregation: Lib.AggregationClause,
): boolean {
  const parts: unknown = Lib.expressionParts(query, stageIndex, aggregation);
  return Lib.isMetricMetadata(parts) || Lib.isMeasureMetadata(parts);
}
