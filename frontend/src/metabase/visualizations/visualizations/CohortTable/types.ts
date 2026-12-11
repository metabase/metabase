import type { DatasetColumn, RowValue } from "metabase-types/api";

export const COHORT_COLUMN_NAMES = [
  "cohort",
  "offset",
  "cohort_size",
  "retained",
] as const;

export type CohortColumnName = (typeof COHORT_COLUMN_NAMES)[number];

export type CohortColumnIndexes = Record<CohortColumnName, number>;

export const COHORT_VALUE_FORMATS = ["percent", "counts"] as const;

export type CohortValueFormat = (typeof COHORT_VALUE_FORMATS)[number];

export const COHORT_COLOR_SCALES = ["table", "column"] as const;

export type CohortColorScale = (typeof COHORT_COLOR_SCALES)[number];

export const COHORT_DENSITIES = ["loose", "compact"] as const;

export type CohortDensity = (typeof COHORT_DENSITIES)[number];

export type CohortTableSettings = {
  "cohort.value_format": CohortValueFormat;
  "cohort.tooltip_columns": CohortTooltipColumn[];
  "cohort.color": string;
  "cohort.color_scale": CohortColorScale;
  "cohort.show_initial_count": boolean;
  "cohort.density": CohortDensity;
};

export type CohortColumns = Record<CohortColumnName, DatasetColumn>;

export type CohortTooltipColumn = {
  name: string;
  title: string;
};

export type CohortCellDetail = {
  title: string;
  value: number;
  column: DatasetColumn;
};

export type CohortCell = {
  offset: number;
  retained: number;
  size: number;
  details: CohortCellDetail[];
};

export type CohortRow = {
  cohort: RowValue;
  initialCount: number | null;
  cells: ReadonlyMap<number, CohortCell>;
};

export type CohortGrid = {
  rows: CohortRow[];
  offsets: number[];
};

export type CohortCellColors = {
  background: string;
  text: string;
};
