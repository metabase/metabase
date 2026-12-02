import type { ClickObject } from "metabase/visualizations/types";
import * as Lib from "metabase-lib";
import type { DatasetColumn, RowValue } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { findReturnedColumn } from "../columns";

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
  const areDimensionsValid =
    dimensions.length > 0 &&
    dimensions.every(
      (dimension): dimension is Lib.AnalysisDrillDimension =>
        dimension !== null,
    );
  return areDimensionsValid ? { type: "actors", dimensions } : null;
};
