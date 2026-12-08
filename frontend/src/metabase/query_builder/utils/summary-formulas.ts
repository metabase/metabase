import type { SummaryGeneratedExpression } from "metabase/redux/store";
import * as Lib from "metabase-lib";

export function makeSummaryFormula(
  query: Lib.Query,
  stageIndex: number,
  name: string,
): SummaryGeneratedExpression | undefined {
  const stageCount = Lib.stageCount(query);
  const index = stageIndex < 0 ? stageCount + stageIndex : stageIndex;
  if (
    index < 0 ||
    index >= stageCount ||
    Lib.queryDisplayInfo(query).isNative
  ) {
    return;
  }
  const expression = Lib.expressions(query, index).find(
    (clause) => Lib.displayInfo(query, index, clause).displayName === name,
  );
  if (!expression) {
    return;
  }
  return {
    stageIndex: index,
    name,
    clause: expression,
  };
}

export type SummaryFormulaRename = {
  stageIndex: number;
  name: string;
  nextName: string;
};

/** Rebuilds the formulas of a stage after a rename or an edit replaced their clauses. */
export function rebuildSummaryFormulas(
  query: Lib.Query,
  formulas: SummaryGeneratedExpression[],
  stageIndex: number,
  renamed?: Pick<SummaryFormulaRename, "name" | "nextName">,
): SummaryGeneratedExpression[] {
  return formulas.map((formula) => {
    if (formula.stageIndex !== stageIndex) {
      return formula;
    }
    const name =
      formula.name === renamed?.name ? renamed.nextName : formula.name;
    return makeSummaryFormula(query, stageIndex, name) ?? formula;
  });
}

export function reconcileSummaryFormulas(
  query: Lib.Query,
  formulas: SummaryGeneratedExpression[],
): SummaryGeneratedExpression[] {
  return formulas.filter((formula) => {
    const current = makeSummaryFormula(query, formula.stageIndex, formula.name);
    if (!current || !Lib.isSameClause(current.clause, formula.clause)) {
      return false;
    }
    return Lib.breakouts(query, formula.stageIndex).some((breakout) => {
      const column = Lib.breakoutColumn(query, formula.stageIndex, breakout);
      if (!column) {
        return false;
      }
      const info = Lib.displayInfo(query, formula.stageIndex, column);
      return info.isCalculated && info.name === formula.name;
    });
  });
}
