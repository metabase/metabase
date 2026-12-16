import * as Lib from "metabase-lib";
import type { DatasetColumn, RowValues } from "metabase-types/api";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import { sampleRowIndexes } from "./sample-rows";
import type { ColumnPreviewSpec, StepPreviewSpec } from "./types";

export type ColumnPreviewData = {
  cols: DatasetColumn[];
  rows: RowValues[];
  calculatedStart: number;
};

/**
 * The result columns in preview order (inputs, then calculated columns), and a sample of
 * rows that shows as many different calculated values as it can. Result columns that the
 * preview doesn't list are dropped.
 *
 * Null when a calculated column is missing from the result, because the rows can't
 * explain the calculated columns then. A summary also needs all its listed columns and
 * rows with one value per column, because the groupings identify its rows.
 */
export function getColumnPreviewData(
  preview: ColumnPreviewSpec,
  cols: DatasetColumn[],
  rows: RowValues[],
): ColumnPreviewData | null {
  const layout = getPreviewColumnLayout(preview, cols);
  if (layout === null) {
    return null;
  }
  const { colIndexes, calculatedStart } = layout;
  const isIncompleteSummary =
    preview.type === "summary" &&
    (colIndexes.length <
      preview.inputColumns.length + preview.calculatedColumns.length ||
      !hasOneValuePerColumn(cols, rows));
  if (isIncompleteSummary) {
    return null;
  }

  const previewRows = getPreviewRows(rows, colIndexes);
  const shownIndexes = sampleRowIndexes(
    previewRows,
    calculatedStart,
    PREVIEW_ROWS_LIMIT,
  );

  return {
    cols: getPreviewCols(preview, cols, layout),
    rows: shownIndexes.map((index) => previewRows[index]),
    calculatedStart,
  };
}

export type PreviewColumnLayout = {
  /** The indexes of the shown result columns, in preview order. */
  colIndexes: number[];
  /** The preview column that each shown result column matches. */
  shownColumns: Lib.ColumnMetadata[];
  calculatedStart: number;
};

/** Null when a calculated column is missing from the result. */
export function getPreviewColumnLayout(
  preview: StepPreviewSpec,
  cols: DatasetColumn[],
): PreviewColumnLayout | null {
  const { query, stageIndex, inputColumns, calculatedColumns } = preview;
  const previewColumns = [...inputColumns, ...calculatedColumns];
  const positions = cols.map((col) =>
    findPreviewColumnIndex(query, stageIndex, col, previewColumns),
  );
  const colIndexes = cols
    .map((_, index) => index)
    .filter(
      (index) =>
        positions[index] >= 0 && positions.indexOf(positions[index]) === index,
    )
    .sort((a, b) => positions[a] - positions[b]);
  const calculatedStart = colIndexes.filter(
    (index) => positions[index] < inputColumns.length,
  ).length;
  if (colIndexes.length - calculatedStart < calculatedColumns.length) {
    return null;
  }
  return {
    colIndexes,
    shownColumns: colIndexes.map((index) => previewColumns[positions[index]]),
    calculatedStart,
  };
}

export function hasOneValuePerColumn(cols: DatasetColumn[], rows: RowValues[]) {
  return rows.every((row) => row.length === cols.length);
}

export function getPreviewRows(rows: RowValues[], colIndexes: number[]) {
  return rows.map((row) => colIndexes.map((index) => row[index]));
}

/** The shown result columns, with the titles that the preview sets. */
export function getPreviewCols(
  preview: StepPreviewSpec,
  cols: DatasetColumn[],
  { colIndexes, shownColumns }: PreviewColumnLayout,
): DatasetColumn[] {
  return colIndexes.map((index, position) => {
    const title = preview.columnTitles?.get(shownColumns[position]);
    return title !== undefined
      ? { ...cols[index], display_name: title }
      : cols[index];
  });
}

function findPreviewColumnIndex(
  query: Lib.Query,
  stageIndex: number,
  col: DatasetColumn,
  previewColumns: Lib.ColumnMetadata[],
) {
  // a result column can have a ref that the stage can't resolve, like an aggregation ref
  // in a stage without aggregations
  try {
    const match = Lib.findMatchingColumn(
      query,
      stageIndex,
      Lib.fromLegacyColumn(query, stageIndex, col),
      previewColumns,
    );
    return match !== null ? previewColumns.indexOf(match) : -1;
  } catch {
    return -1;
  }
}
