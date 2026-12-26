import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

import {
  getDefaultFormulaName,
  getEditedExpression,
} from "../../../components/FormulaEditor/utils";
import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";

/**
 * The query with the drafted custom column, and the name of that column. A new column
 * takes the name the user gave it, or is named after its formula. An edited column keeps
 * a custom name.
 */
export function getExpressionDraftQuery(
  query: Lib.Query,
  stageIndex: number,
  editedClause: Lib.ExpressionClause | undefined,
  { clause, formula }: FormulaDraft,
  hasCustomName: boolean,
  customName?: string,
): { query: Lib.Query; name: string } {
  const defaultName = getDefaultFormulaName(formula);
  if (editedClause === undefined) {
    const name = getUniqueExpressionName(
      query,
      stageIndex,
      customName ?? defaultName,
    );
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

  return getEditedExpression(
    query,
    stageIndex,
    editedClause,
    { name: defaultName, clause, source: formula },
    hasCustomName,
  );
}
