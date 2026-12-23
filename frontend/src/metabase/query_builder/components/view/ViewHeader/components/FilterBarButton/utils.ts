import * as Lib from "metabase-lib";

const countConditions = (
  parts: Lib.ExpressionParts | Lib.ExpressionArg,
): number => {
  const isCompound =
    Lib.isExpressionParts(parts) &&
    (parts.operator === "and" || parts.operator === "or");
  return isCompound
    ? parts.args.reduce((count: number, arg) => count + countConditions(arg), 0)
    : 1;
};

/** The number of filter conditions in all stages, counting each operand of an AND or OR on its own */
export const getFilterConditionCount = (query: Lib.Query): number =>
  Lib.stageIndexes(query)
    .flatMap((stageIndex) =>
      Lib.filters(query, stageIndex).map((filter) =>
        countConditions(Lib.expressionParts(query, stageIndex, filter)),
      ),
    )
    .reduce((total, count) => total + count, 0);
