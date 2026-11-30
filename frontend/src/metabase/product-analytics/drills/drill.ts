import type { ClickObject } from "metabase/visualizations/types";
import type * as Lib from "metabase-lib";
import type { DatasetColumn, RowValue } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

const isDrillDimension = (
  value: unknown,
): value is Lib.AnalysisDrillDimension =>
  isObject(value) && value.column_ref != null && value.value !== undefined;

/** Whether a stored value is a drill the planner can read. */
export const isAnalysisDrill = (value: unknown): value is Lib.AnalysisDrill =>
  isObject(value) &&
  value.type === "actors" &&
  Array.isArray(value.dimensions) &&
  value.dimensions.length > 0 &&
  value.dimensions.every(isDrillDimension);

const toDrillDimension = (
  column: DatasetColumn,
  value: RowValue,
): Lib.AnalysisDrillDimension | null =>
  column.field_ref != null ? { column_ref: column.field_ref, value } : null;

/**
 * A drill to the actors in the clicked cell of an analysis's chart. `null`
 * when the click isn't on a cell, like a click on a legend.
 */
export const getClickedDrill = (
  clicked: ClickObject,
): Lib.AnalysisDrill | null => {
  const dimensions = (clicked.dimensions ?? []).map(({ column, value }) =>
    toDrillDimension(column, value),
  );
  const areDimensionsValid =
    dimensions.length > 0 &&
    dimensions.every(
      (dimension): dimension is Lib.AnalysisDrillDimension =>
        dimension !== null,
    );
  return areDimensionsValid ? { type: "actors", dimensions } : null;
};
