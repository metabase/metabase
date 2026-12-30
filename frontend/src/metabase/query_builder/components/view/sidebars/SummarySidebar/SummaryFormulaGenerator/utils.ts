import { getFormulaColumns } from "metabase/querying/components/FormulaEditor";
import { getAiFormulaRequest } from "metabase/querying/components/expressions/AiFormulaGenerator";
import { diagnoseAndCompile } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type {
  Database,
  GenerateCustomExpressionRequest,
} from "metabase-types/api";

import type { SummaryWellId } from "../types";

export function getFormulaMode(
  wellId: SummaryWellId,
): GenerateCustomExpressionRequest["mode"] {
  return wellId === "values" ? "aggregation" : "expression";
}

export function getFormulaRequest(
  query: Lib.Query,
  stageIndex: number,
  wellId: SummaryWellId,
  prompt: string,
) {
  const expressionMode = getFormulaMode(wellId);
  return getAiFormulaRequest({
    query,
    stageIndex,
    expressionMode,
    prompt,
    columns: getFormulaColumns(query, stageIndex, expressionMode),
  });
}

/** Compiles a generated formula against what the formula editor offers in the well. */
export function compileFormula(
  query: Lib.Query,
  stageIndex: number,
  wellId: SummaryWellId,
  source: string,
  database: Database | undefined,
) {
  const mode = getFormulaMode(wellId);
  return diagnoseAndCompile({
    source,
    expressionMode: mode,
    query,
    stageIndex,
    database,
    availableColumns: getFormulaColumns(query, stageIndex, mode),
    availableMetrics:
      mode === "aggregation"
        ? Lib.availableMetrics(query, stageIndex)
        : undefined,
  });
}
