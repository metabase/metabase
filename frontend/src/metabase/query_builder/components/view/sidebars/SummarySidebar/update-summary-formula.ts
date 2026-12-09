import type { SummaryGeneratedExpression } from "metabase/redux/store";
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import {
  makeSummaryFormula,
  reconcileSummaryFormulas,
} from "../../../../utils/summary-formulas";

import { removeUnusedFormula } from "./formula-ownership";
import type { SummaryQueryChangeOptions } from "./types";
import { getDimensionItems } from "./utils";

type Options = SummaryQueryChangeOptions & {
  query: Lib.Query;
  nextQuery: Lib.Query;
  stageIndex: number;
  generatedExpressions: SummaryGeneratedExpression[];
};

function isSameFormula(
  formula: SummaryGeneratedExpression | undefined,
  otherFormula: SummaryGeneratedExpression,
) {
  return (
    isNotNull(formula) && Lib.isSameClause(formula.clause, otherFormula.clause)
  );
}

export function updateSummaryFormula({
  query,
  nextQuery,
  stageIndex,
  generatedExpressions,
  isFormulaCreated,
  renamedFormulas = [],
  editedFormula,
}: Options) {
  const getStageNumber = (stageIndex: number) =>
    stageIndex < 0 ? Lib.stageCount(query) + stageIndex : stageIndex;
  const index = getStageNumber(stageIndex);
  const owned = reconcileSummaryFormulas(query, generatedExpressions).map(
    (formula) => {
      const isRewrite = renamedFormulas.length > 0 || editedFormula === true;
      if (!isRewrite || formula.stageIndex < index) {
        return formula;
      }
      // a rename or an edit replaces the changed formulas with new clause
      const name =
        renamedFormulas.find(
          (rename) =>
            getStageNumber(rename.stageIndex) === formula.stageIndex &&
            rename.name === formula.name,
        )?.nextName ?? formula.name;
      return makeSummaryFormula(nextQuery, formula.stageIndex, name) ?? formula;
    },
  );
  let formulas = owned;

  if (isFormulaCreated) {
    const existingNames = Lib.expressions(query, index).map(
      (clause) => Lib.displayInfo(query, index, clause).displayName,
    );
    const created = Lib.expressions(nextQuery, index)
      .map((clause) => Lib.displayInfo(nextQuery, index, clause).displayName)
      .filter((name) => !existingNames.includes(name))
      .map((name) => makeSummaryFormula(nextQuery, index, name))
      .filter(isNotNull);
    formulas = [...formulas, ...created];
  }

  const groupingNames = getDimensionItems(nextQuery, index).flatMap((item) =>
    item.expression
      ? [Lib.displayInfo(nextQuery, index, item.expression).displayName]
      : [],
  );
  const removed = owned.filter(
    (formula) =>
      formula.stageIndex === index &&
      !groupingNames.includes(formula.name) &&
      isSameFormula(
        makeSummaryFormula(nextQuery, index, formula.name),
        formula,
      ),
  );
  const cleanedQuery = removed.reduce((currentQuery, formula) => {
    const expression = Lib.expressions(currentQuery, index).find(
      (clause) =>
        Lib.displayInfo(currentQuery, index, clause).displayName ===
        formula.name,
    );
    return expression
      ? removeUnusedFormula(currentQuery, index, expression)
      : currentQuery;
  }, nextQuery);
  return {
    query: cleanedQuery,
    generatedExpressions: reconcileSummaryFormulas(cleanedQuery, formulas),
  };
}
