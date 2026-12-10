import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

import {
  editExpression,
  findExpression,
  getDefaultFormulaName,
} from "../../../components/FormulaEditor";
import type { NotebookEditorTarget } from "../NotebookEditorProvider";

export type ExpressionDraft = {
  clause: Lib.ExpressionClause;
  /** The formula on one line. The default column name comes from it. */
  formula: string;
};

/**
 * The query with the drafted custom column, and the name of that column. A new column
 * is named after its formula. An edited column keeps a custom name.
 */
export function getExpressionDraftQuery(
  query: Lib.Query,
  stageIndex: number,
  target: NotebookEditorTarget,
  { clause, formula }: ExpressionDraft,
  hasCustomName: boolean,
): { query: Lib.Query; name: string } | undefined {
  const defaultName = getDefaultFormulaName(formula);
  if (target.type === "new") {
    const name = getUniqueExpressionName(query, stageIndex, defaultName);
    return {
      query: Lib.expression(
        query,
        stageIndex,
        name,
        Lib.withExpressionName(clause, name),
      ),
      name,
    };
  }

  const expression = findExpression(query, stageIndex, target.clause);
  if (expression == null) {
    return undefined;
  }
  return editExpression(
    query,
    stageIndex,
    expression.clause,
    { name: defaultName, clause, source: formula },
    hasCustomName,
  );
}
