import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

/**
 * The clauses that use the column follow the new name. A name that is taken gets a suffix.
 *
 * This file stays apart from `./utils`, which loads CodeMirror, so that the step can
 * rename a column without loading the editor at first paint.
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
