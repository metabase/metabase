import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";
import type { VisualizationSettings } from "metabase-types/api";

import type { SummaryFormulaRename } from "../../../utils/summary-formulas";

export type ColumnExpression = {
  query: Lib.Query;
  stageIndex: number;
  expression: Lib.ExpressionClause;
};

type RenameColumnExpressionOptions = ColumnExpression & {
  question: Question;
  columnKey: string;
  settings: VisualizationSettings;
};

export type ColumnExpressionRename = {
  question: Question;
  renamedFormula: SummaryFormulaRename;
};

function getColumnTitle(settings: VisualizationSettings, columnKey: string) {
  return settings.column_settings?.[columnKey]?.column_title?.trim();
}

function withoutColumnTitle(
  settings: VisualizationSettings,
  columnKey: string,
): VisualizationSettings {
  const { [columnKey]: columnSettings, ...otherColumnSettings } =
    settings.column_settings ?? {};
  const { column_title: _columnTitle, ...otherSettings } = columnSettings ?? {};
  return {
    ...settings,
    column_settings:
      Object.keys(otherSettings).length > 0
        ? { ...otherColumnSettings, [columnKey]: otherSettings }
        : otherColumnSettings,
  };
}

/**
 * Gives a custom column the title that its column settings set. The title moves from the
 * settings to the query, so the sidebar and the notebook editor show the same name as the header.
 */
export function renameColumnExpression({
  question,
  query,
  stageIndex,
  expression,
  columnKey,
  settings,
}: RenameColumnExpressionOptions): ColumnExpressionRename | undefined {
  const title = getColumnTitle(settings, columnKey);
  const { displayName } = Lib.displayInfo(query, stageIndex, expression);
  if (!title || title === displayName) {
    return undefined;
  }

  const nextName = getUniqueExpressionName(query, stageIndex, title);
  const nextQuery = Lib.replaceClause(
    query,
    stageIndex,
    expression,
    Lib.withExpressionName(expression, nextName),
  );
  return {
    question: question
      .setQuery(nextQuery)
      .setSettings(withoutColumnTitle(settings, columnKey)),
    renamedFormula: {
      stageIndex:
        stageIndex < 0 ? Lib.stageCount(query) + stageIndex : stageIndex,
      name: displayName,
      nextName,
    },
  };
}
