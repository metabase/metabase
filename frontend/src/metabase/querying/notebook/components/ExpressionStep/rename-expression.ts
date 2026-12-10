import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

/**
 * Gives a custom column a new name. The formulas and clauses that use the column
 * follow the new name.
 *
 * This file stays apart from `./utils`, which loads the formula editor, so that the
 * step can rename a column without loading CodeMirror at first paint.
 */
export function renameExpression(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause,
  name: string,
): Lib.Query {
  const uniqueName = getUniqueExpressionName(query, stageIndex, name);
  return Lib.replaceClause(
    query,
    stageIndex,
    clause,
    Lib.withExpressionName(clause, uniqueName),
  );
}
