import { c } from "ttag";

import { extractRemappedColumns } from "metabase/viz-core";
import type {
  DatasetColumn,
  DatasetData,
  RowValue,
  RowValues,
} from "metabase-types/api";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import {
  type ColumnPreviewData,
  getPreviewCols,
  getPreviewColumnLayout,
  getPreviewRows,
  hasOneValuePerColumn,
} from "./column-preview-data";
import { sampleRowIndexes } from "./sample-rows";
import type { FilterOutcomes, FilterPreviewSpec } from "./types";

const ROWS_PER_OUTCOME_LIMIT = PREVIEW_ROWS_LIMIT / 2;

const IN_RESULT_COLUMN_NAME = "in_result";

export type FilterPreviewData = ColumnPreviewData & {
  filterOutcomes: FilterOutcomes;
};

/**
 * Up to 5 matching rows, then up to 5 excluded rows, or up to 10 rows when the other
 * outcome has none. Each outcome cell becomes true or false, under its filter's name.
 *
 * Every filter is true on a matching row. On an excluded row, a filter matches only when
 * its value is true, or 1 for databases without a boolean type; false, 0 and empty values
 * don't match. With several filters, an In result column tells which request the row
 * came from.
 *
 * Null when an outcome column is missing from a result, when the results don't show the
 * same columns, or when a row doesn't have one value per column.
 */
export function getFilterPreviewData(
  preview: FilterPreviewSpec,
  matchesData: DatasetData,
  excludedData: DatasetData,
): FilterPreviewData | null {
  // the extraction drops the remapped values, which can hide a row that misses one
  const hasRawValuePerColumn = [matchesData, excludedData].every(
    ({ cols, rows }) => hasOneValuePerColumn(cols, rows),
  );
  if (!hasRawValuePerColumn) {
    return null;
  }
  const matches = extractRemappedColumns(matchesData);
  const excluded = extractRemappedColumns(excludedData);
  const matchesLayout = getPreviewColumnLayout(preview, matches.cols);
  const excludedLayout = getPreviewColumnLayout(preview, excluded.cols);
  const hasSameLayout =
    matchesLayout !== null &&
    excludedLayout !== null &&
    matchesLayout.calculatedStart === excludedLayout.calculatedStart &&
    matchesLayout.shownColumns.length === excludedLayout.shownColumns.length &&
    matchesLayout.shownColumns.every(
      (column, position) => column === excludedLayout.shownColumns[position],
    );
  const hasValuePerColumn = [matches, excluded].every(({ cols, rows }) =>
    hasOneValuePerColumn(cols, rows),
  );
  if (!hasSameLayout || !hasValuePerColumn) {
    return null;
  }

  const { calculatedStart } = matchesLayout;
  const matchesRows = getPreviewRows(matches.rows, matchesLayout.colIndexes);
  const excludedRows = getPreviewRows(excluded.rows, excludedLayout.colIndexes);
  const [matchesCount, excludedCount] = getShownRowCounts(
    matchesRows.length,
    excludedRows.length,
  );
  const hasInResult = preview.calculatedColumns.length > 1;
  const toOutcomeRow = (row: RowValues, isMatchingRow: boolean): RowValues => [
    ...row.slice(0, calculatedStart),
    ...row
      .slice(calculatedStart)
      .map((value) => isMatchingRow || isTrueOutcome(value)),
    ...(hasInResult ? [isMatchingRow] : []),
  ];
  const rows = [
    ...sampleRowIndexes(matchesRows, calculatedStart, matchesCount).map(
      (index) => toOutcomeRow(matchesRows[index], true),
    ),
    ...sampleRowIndexes(excludedRows, calculatedStart, excludedCount).map(
      (index) => toOutcomeRow(excludedRows[index], false),
    ),
  ];

  const cols = getPreviewCols(preview, matches.cols, matchesLayout).map(
    (col, position) =>
      withMergedRemapping(
        col,
        excluded.cols[excludedLayout.colIndexes[position]],
      ),
  );
  return {
    cols: hasInResult ? [...cols, getInResultColumn(matches.cols)] : cols,
    rows,
    calculatedStart,
    filterOutcomes: { inResultIndex: hasInResult ? cols.length : null },
  };
}

function getShownRowCounts(matchesCount: number, excludedCount: number) {
  if (matchesCount === 0 || excludedCount === 0) {
    return [
      Math.min(matchesCount, PREVIEW_ROWS_LIMIT),
      Math.min(excludedCount, PREVIEW_ROWS_LIMIT),
    ];
  }
  return [
    Math.min(matchesCount, ROWS_PER_OUTCOME_LIMIT),
    Math.min(excludedCount, ROWS_PER_OUTCOME_LIMIT),
  ];
}

/** The remapped values of both results, because each result has its own rows. */
function withMergedRemapping(
  matchesCol: DatasetColumn,
  excludedCol: DatasetColumn,
): DatasetColumn {
  if (matchesCol.remapping === undefined) {
    return matchesCol;
  }
  return {
    ...matchesCol,
    remapping: new Map([
      ...matchesCol.remapping,
      ...(excludedCol.remapping ?? []),
    ]),
    remapped_to_column:
      matchesCol.remapped_to_column ?? excludedCol.remapped_to_column,
  };
}

function isTrueOutcome(value: RowValue) {
  return value === true || value === 1;
}

/** Named apart from the result columns, because the grid tells columns apart by name. */
function getInResultColumn(resultCols: DatasetColumn[]): DatasetColumn {
  const names = new Set(resultCols.map((col) => col.name));
  let name = IN_RESULT_COLUMN_NAME;
  for (let suffix = 2; names.has(name); suffix++) {
    name = `${IN_RESULT_COLUMN_NAME}_${suffix}`;
  }
  return {
    name,
    display_name: c(
      "Title of a filter preview column that tells if the row stays in the step's result",
    ).t`In result`,
    source: "fields",
    base_type: "type/Boolean",
    effective_type: "type/Boolean",
  };
}
