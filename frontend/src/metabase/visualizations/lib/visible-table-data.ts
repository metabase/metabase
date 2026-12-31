import * as DataGrid from "metabase/visualizations/lib/data_grid";
import {
  type ComputedVisualizationSettings,
  type ShowWarning,
  isPivoted,
} from "metabase/viz-core";
import { findColumnIndexesForColumnSettings } from "metabase-lib/v1/queries/utils/dataset";
import type { DatasetColumn, DatasetData, RawSeries } from "metabase-types/api";

export type VisibleTableData = Pick<
  DatasetData,
  "cols" | "rows" | "results_timezone" | "rows_truncated" | "sourceRows"
>;

/** Whether tables leave the column out, whatever the `table.columns` setting says. */
export function isHiddenInTables({ visibility_type }: DatasetColumn) {
  return (
    visibility_type === "details-only" ||
    visibility_type === "sensitive" ||
    visibility_type === "retired"
  );
}

export function getClassicPivotColumnIndexes(
  data: Pick<DatasetData, "cols">,
  settings: ComputedVisualizationSettings,
) {
  const pivotIndex = data.cols.findIndex(
    (col) => col.name === settings["table.pivot_column"],
  );
  const cellIndex = data.cols.findIndex(
    (col) => col.name === settings["table.cell_column"],
  );
  const normalIndex = data.cols.findIndex(
    (_col, index) => index !== pivotIndex && index !== cellIndex,
  );
  return { pivotIndex, cellIndex, normalIndex };
}

export function getVisibleTableData({
  series,
  settings,
  isShowingDetailsOnlyColumns = false,
  isShowingDisabledColumns = isShowingDetailsOnlyColumns,
  showWarning,
}: {
  series: RawSeries;
  settings: ComputedVisualizationSettings;
  isShowingDetailsOnlyColumns?: boolean;
  isShowingDisabledColumns?: boolean;
  showWarning?: ShowWarning;
}): VisibleTableData {
  const [{ data }] = series;

  if (isPivoted(series, settings)) {
    const { pivotIndex, cellIndex, normalIndex } = getClassicPivotColumnIndexes(
      data,
      settings,
    );
    return {
      ...DataGrid.pivot(
        data,
        normalIndex,
        pivotIndex,
        cellIndex,
        settings,
        showWarning,
      ),
      results_timezone: data.results_timezone,
    };
  }

  const { cols, rows, results_timezone, rows_truncated } = data;
  const columnSettings = settings["table.columns"] ?? [];

  const isColumnVisible = (columnIndex: number, settingIndex: number) => {
    if (columnIndex < 0) {
      return false;
    }
    if (isHiddenInTables(cols[columnIndex]) && !isShowingDetailsOnlyColumns) {
      return false;
    }
    return isShowingDisabledColumns || columnSettings[settingIndex].enabled;
  };

  const columnIndexes = findColumnIndexesForColumnSettings(
    cols,
    columnSettings,
  ).filter(isColumnVisible);

  return {
    cols: columnIndexes.map((i) => cols[i]),
    rows: rows.map((row) => columnIndexes.map((i) => row[i])),
    results_timezone,
    rows_truncated,
  };
}
