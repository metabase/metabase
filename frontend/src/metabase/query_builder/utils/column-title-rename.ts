import { isEmpty } from "metabase/utils/validate";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";
import type { DatasetColumn, VisualizationSettings } from "metabase-types/api";

import { findColumnLastStageExpression } from "../components/view/ColumnFormulaBar/utils";
import { getInPlaceColumnSplit } from "../components/view/sidebars/SummarySidebar/pivot-question";
import {
  getValueItems,
  isFormulaValue,
} from "../components/view/sidebars/SummarySidebar/utils";

import type { SummaryFormulaRename } from "./summary-formulas";

const STAGE_INDEX = -1;

/** The columns of a stage cut a name that is longer than this number of bytes. */
const MAX_COLUMN_NAME_BYTES = 60;

type RenameTarget =
  | { kind: "expression"; clause: Lib.ExpressionClause }
  | { kind: "aggregation"; clause: Lib.AggregationClause };

export type ColumnTitleRename = {
  question: Question;
  /** Set when the renamed clause is a custom column. */
  renamedFormula?: SummaryFormulaRename;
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
  const item = getValueItems(query, STAGE_INDEX).find(
    (item) => item.key === column.name,
  );
  return item && isFormulaValue(item) ? item.clause : undefined;
}

function findRenameTarget(
  query: Lib.Query,
  column: DatasetColumn,
): RenameTarget | undefined {
  const expression = findColumnLastStageExpression(query, column);
  if (expression) {
    return { kind: "expression", clause: expression };
  }
  const aggregation = findFormulaAggregation(query, column);
  if (aggregation) {
    return { kind: "aggregation", clause: aggregation };
  }
  return undefined;
}

/**
 * Whether the clause cannot take the name. The columns of a stage cut long names and make names
 * unique without regard to letter case, but the results do not. The settings of the column would
 * then move to a name that the results do not have.
 */
function isNameTaken(
  query: Lib.Query,
  target: RenameTarget,
  name: string,
  columnName: string,
) {
  if (
    target.kind === "expression" &&
    getUniqueExpressionName(query, STAGE_INDEX, name) !== name
  ) {
    return true;
  }
  if (new TextEncoder().encode(name).length > MAX_COLUMN_NAME_BYTES) {
    return true;
  }
  const lowerCaseName = name.toLowerCase();
  return Lib.returnedColumns(query, STAGE_INDEX).some((column) => {
    const info = Lib.displayInfo(query, STAGE_INDEX, column);
    return (
      info.name !== columnName &&
      (info.longDisplayName === name ||
        info.name.toLowerCase() === lowerCaseName)
    );
  });
}

/**
 * Renames the clause behind a result column to the title in its column settings, so the summary
 * sidebar and the notebook editor show the same name as the header.
 *
 * The clause is a custom column of the last stage, also when the stage groups by it, or a
 * summary value that is a formula or has a custom name.
 *
 * The title leaves the settings when the header shows the clause name alone. A grouping with a
 * unit shows "<name>: <unit>", so its title stays and the header keeps the typed text.
 *
 * Returns undefined when the column has no such clause, when it has no title or the header
 * already shows the title, and when the clause cannot take the title as its name. The title
 * then stays a display setting.
 */
export function getColumnTitleRename(
  question: Question,
  column: DatasetColumn,
): ColumnTitleRename | undefined {
  const query = question.query();
  const settings = question.settings();
  const columnKey = getColumnKey(column);
  const title = getColumnTitle(settings, columnKey)?.trim();
  if (isEmpty(title) || title === column.display_name) {
    return undefined;
  }
  const target = findRenameTarget(query, column);
  if (!target) {
    return undefined;
  }
  const { displayName } = Lib.displayInfo(query, STAGE_INDEX, target.clause);
  if (title === displayName || isNameTaken(query, target, title, column.name)) {
    return undefined;
  }

  const nextQuery = Lib.replaceClause(
    query,
    STAGE_INDEX,
    target.clause,
    Lib.withExpressionName(target.clause, title),
  );
  const isNameTheHeader = column.display_name === displayName;
  const columnSplit = getInPlaceColumnSplit(question, nextQuery);
  const nextSettings = {
    ...(isNameTheHeader ? withoutColumnTitle(settings, columnKey) : settings),
    ...(columnSplit && { "pivot_table.column_split": columnSplit }),
  };
  return {
    question: question.setQuery(nextQuery).setSettings(nextSettings),
    renamedFormula:
      target.kind === "expression"
        ? { name: displayName, nextName: title }
        : undefined,
  };
}
