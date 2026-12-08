import { isEmpty } from "metabase/utils/validate";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";
import type { DatasetColumn, VisualizationSettings } from "metabase-types/api";

import type { SummaryFormulaRename } from "../../../utils/summary-formulas";
import {
  findColumnExpression,
  findColumnLastStageExpression,
} from "../ColumnFormulaBar/utils";
import {
  getValueItems,
  isFormulaValue,
} from "../sidebars/SummarySidebar/utils";

type RenameTarget = {
  query: Lib.Query;
  stageIndex: number;
  clause: Lib.ExpressionClause | Lib.AggregationClause;
  isExpression: boolean;
};

export type ColumnTitleRename = {
  question: Question;
  renameDetail?: SummaryFormulaRename;
};

export function getColumnTitle(
  settings: VisualizationSettings | undefined,
  columnKey: string,
) {
  return settings?.column_settings?.[columnKey]?.column_title;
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

function findFormulaAggregation(query: Lib.Query, column: DatasetColumn) {
  if (column.source !== "aggregation") {
    return undefined;
  }
  const item = getValueItems(query, -1).find(
    (item) => item.key === column.name,
  );
  return item && isFormulaValue(item) ? item.clause : undefined;
}

function findRenameTarget(
  question: Question,
  column: DatasetColumn,
): RenameTarget | undefined {
  const returned = Lib.asReturned(question.query(), -1, question.id());
  const expression = findColumnExpression(
    returned.query,
    returned.stageIndex,
    column,
  );
  if (expression) {
    return { ...returned, clause: expression, isExpression: true };
  }
  const query = question.query();
  const groupingExpression = findColumnLastStageExpression(query, column);
  if (groupingExpression) {
    return {
      query,
      stageIndex: -1,
      clause: groupingExpression,
      isExpression: true,
    };
  }
  const aggregation = findFormulaAggregation(query, column);
  if (aggregation) {
    return { query, stageIndex: -1, clause: aggregation, isExpression: false };
  }
  return undefined;
}

/**
 * Gives the custom column or the Summarize by formula behind a column the title that its column
 * settings set. The title moves from the settings to the query, so the sidebar and the notebook
 * editor show the same name as the header.
 *
 * Returns undefined when the column has no such formula, the settings have no title, or the
 * title is the current name.
 */
export function getColumnTitleRename(
  question: Question,
  column: DatasetColumn,
): ColumnTitleRename | undefined {
  const columnKey = getColumnKey(column);
  const settings = question.settings();
  const title = getColumnTitle(settings, columnKey)?.trim();
  if (isEmpty(title)) {
    return undefined;
  }
  const target = findRenameTarget(question, column);
  if (!target) {
    return undefined;
  }

  const { query, stageIndex, clause, isExpression } = target;
  const { displayName } = Lib.displayInfo(query, stageIndex, clause);
  if (title === displayName) {
    return undefined;
  }
  const nextName = isExpression
    ? getUniqueExpressionName(query, stageIndex, title)
    : title;
  const nextQuery = Lib.replaceClause(
    query,
    stageIndex,
    clause,
    Lib.withExpressionName(clause, nextName),
  );
  return {
    question: question
      .setQuery(nextQuery)
      .setSettings(withoutColumnTitle(settings, columnKey)),
    renameDetail: isExpression
      ? {
          stageIndex:
            stageIndex < 0 ? Lib.stageCount(query) + stageIndex : stageIndex,
          name: displayName,
          nextName,
        }
      : undefined,
  };
}
