import * as Lib from "metabase-lib";

export function getInitialOperator(
  query: Lib.Query,
  stageIndex: number,
  operators: Lib.AggregationOperator[],
) {
  const operator = operators.find(
    (operator) => Lib.displayInfo(query, stageIndex, operator).selected,
  );
  return operator ?? null;
}

/**
 * An aggregation that the expression editor shows: a custom expression, or an aggregation
 * with a custom name.
 */
export function isExpressionAggregation(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.AggregationClause,
  operators: Lib.AggregationOperator[],
): boolean {
  const isCustomExpression =
    getInitialOperator(query, stageIndex, operators) === null;
  const hasCustomName = Boolean(
    Lib.displayInfo(query, stageIndex, clause)?.isNamed,
  );
  return isCustomExpression || hasCustomName;
}
