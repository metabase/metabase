import * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import type { CompileResult } from "./compile-expression";
import { diagnoseAndCompile } from "./diagnostics";
import { columnsForExpressionMode } from "./mode";

type CompileFormulaOptions = {
  source: string;
  expressionMode: Lib.ExpressionMode;
  query: Lib.Query;
  stageIndex: number;
  database: Pick<Database, "features"> | undefined;
};

/**
 * Compiles a new formula against what the formula editors offer in the mode. The result has an error
 * when the editors would reject the formula. Without a database, functions that it doesn't support pass.
 */
export function compileFormula({
  source,
  expressionMode,
  query,
  stageIndex,
  database,
}: CompileFormulaOptions): CompileResult {
  return diagnoseAndCompile({
    source,
    expressionMode,
    query,
    stageIndex,
    database,
    availableColumns: columnsForExpressionMode({
      query,
      stageIndex,
      expressionMode,
    }),
    availableMetrics:
      expressionMode === "aggregation"
        ? Lib.availableMetrics(query, stageIndex)
        : undefined,
  });
}
