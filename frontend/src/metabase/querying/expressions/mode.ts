import { t } from "ttag";

import * as Lib from "metabase-lib";

import { clausesForMode, getClauseDefinition, isDefinedClause } from "./clause";
import { DiagnosticError } from "./errors";

const MODE_DISPLAY_NAMES: Record<Lib.ExpressionMode, () => string> = {
  expression: () => t`expression`,
  filter: () => t`filter`,
  aggregation: () => t`aggregation`,
};

export function expressionModeDisplayName(expressionMode: Lib.ExpressionMode) {
  return MODE_DISPLAY_NAMES[expressionMode]();
}

/**
 * Whether the editor offers the function in this mode, as autocomplete does. The formula check
 * uses `checkExpressionModeSupportsClause`, which also allows Offset outside summaries.
 */
export function expressionModeSupportsClause(
  expressionMode: Lib.ExpressionMode,
  operator: string,
) {
  return clausesForMode(expressionMode).some(
    (clause) => clause.name === operator,
  );
}

export function checkExpressionModeSupportsClause(
  expressionMode: Lib.ExpressionMode,
  operator: string,
) {
  if (!isDefinedClause(operator)) {
    throw new DiagnosticError(t`Unknown operator ${operator}`);
  }

  const clause = getClauseDefinition(operator);
  if (clause.type === "aggregation" && expressionMode !== "aggregation") {
    return new DiagnosticError(
      t`Aggregations like ${clause.displayName} are not allowed when building a custom ${expressionModeDisplayName(expressionMode)}`,
    );
  }

  return null;
}

export function columnsForExpressionMode({
  query,
  stageIndex = -1,
  expressionIndex,
  expressionMode,
}: {
  query: Lib.Query;
  stageIndex?: number;
  expressionIndex?: number;
  expressionMode: Lib.ExpressionMode;
}) {
  if (expressionMode === "aggregation") {
    return Lib.aggregableColumns(query, stageIndex, expressionIndex);
  }
  return Lib.expressionableColumns(query, stageIndex, expressionIndex);
}
