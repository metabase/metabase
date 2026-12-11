import { getNullDisplayValue } from "metabase/utils/constants";
import { isEmpty } from "metabase/utils/validate";
import { formatValue } from "metabase/value-formatting";
import type { ClickObject } from "metabase/visualizations/types";
import { getComputedSettingsForSeries } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  ColumnSettings,
  DatasetColumn,
  RawSeries,
  RowValue,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { findReturnedColumn } from "../columns";

const STAGE_INDEX = -1;

const isDrillDimension = (
  value: unknown,
): value is Lib.AnalysisDrillDimension =>
  isObject(value) &&
  Lib.isColumnUniqueKey(value.column) &&
  value.value !== undefined;

/** Whether a stored value is a drill the planner can read. */
export const isAnalysisDrill = (value: unknown): value is Lib.AnalysisDrill =>
  isObject(value) &&
  value.type === "actors" &&
  Array.isArray(value.dimensions) &&
  value.dimensions.length > 0 &&
  value.dimensions.every(isDrillDimension);

const toDrillDimension = (
  query: Lib.Query,
  column: DatasetColumn,
  value: RowValue,
): Lib.AnalysisDrillDimension | null => {
  const queryColumn = findReturnedColumn(query, column.name);
  return queryColumn !== undefined
    ? { column: Lib.columnUniqueKey(queryColumn), value }
    : null;
};

/**
 * A drill to the actors in the clicked cell of the chart of an analysis's
 * `query`. `null` when the click isn't on a cell, like a click on a legend.
 */
export const getClickedDrill = (
  query: Lib.Query,
  clicked: ClickObject,
): Lib.AnalysisDrill | null => {
  const dimensions = (clicked.dimensions ?? []).map(({ column, value }) =>
    toDrillDimension(query, column, value),
  );
  // A cell has a value for each of the query's breakouts. A legend item of a
  // broken-out chart has only its series' value.
  const breakoutCount = Lib.breakouts(query, STAGE_INDEX).length;
  const areDimensionsValid =
    dimensions.length > 0 &&
    dimensions.length === breakoutCount &&
    dimensions.every(
      (dimension): dimension is Lib.AnalysisDrillDimension =>
        dimension !== null,
    );
  return areDimensionsValid ? { type: "actors", dimensions } : null;
};

/** A clicked value, and how the chart shows it. */
export type DrillValue = {
  value: RowValue;
  displayValue: string;
};

const formatDrillValue = (value: RowValue, columnSettings: ColumnSettings) =>
  isEmpty(value)
    ? getNullDisplayValue()
    : String(formatValue(value, columnSettings));

/**
 * The values of `drill`'s dimensions, by the name of the column of `query`
 * each is in, formatted with the column settings of `series`, the chart of
 * `query`. A dimension whose column isn't in both is left out.
 */
export const getDrillValues = (
  query: Lib.Query,
  series: RawSeries,
  drill: Lib.AnalysisDrill,
): Map<string, DrillValue> => {
  const columns = series[0]?.data.cols ?? [];
  const settings = getComputedSettingsForSeries(series);
  const queryColumns = Lib.returnedColumns(query, STAGE_INDEX);
  return new Map(
    drill.dimensions.flatMap(({ column: columnKey, value }) => {
      const queryColumn = queryColumns.find(
        (column) => Lib.columnUniqueKey(column) === columnKey,
      );
      const name =
        queryColumn !== undefined
          ? Lib.displayInfo(query, STAGE_INDEX, queryColumn).name
          : undefined;
      const column = columns.find((column) => column.name === name);
      if (name === undefined || column === undefined) {
        return [];
      }
      const columnSettings = settings.column?.(column) ?? { column };
      const entry: [string, DrillValue] = [
        name,
        {
          value,
          displayValue: formatDrillValue(value, columnSettings),
        },
      ];
      return [entry];
    }),
  );
};
