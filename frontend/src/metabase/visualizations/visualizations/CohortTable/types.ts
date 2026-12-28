import type { DatasetColumn, DatetimeUnit, RowValue } from "metabase-types/api";

/** The names of the result's columns that the table reads. */
export const COHORT_COLUMN_NAMES = {
  cohort: "__mb_cohort",
  offset: "__mb_offset",
  cohort_size: "__mb_cohort_size",
  retained: "__mb_retained",
} as const;

type CohortColumnName = keyof typeof COHORT_COLUMN_NAMES;

export const COHORT_VALUE_FORMATS = ["percent", "counts"] as const;

export type CohortValueFormat = (typeof COHORT_VALUE_FORMATS)[number];

export const COHORT_COLOR_SCALES = ["table", "column"] as const;

export type CohortColorScale = (typeof COHORT_COLOR_SCALES)[number];

export const COHORT_DENSITIES = ["loose", "compact"] as const;

type CohortDensity = (typeof COHORT_DENSITIES)[number];

/**
 * The table's computed settings. None are optional, because the definition
 * gives each one a default, and uses it in place of an invalid stored value.
 */
export type CohortTableSettings = {
  "cohort.value_format": CohortValueFormat;
  "cohort.tooltip_columns": string[];
  "cohort.color": string;
  "cohort.color_scale": CohortColorScale;
  "cohort.show_initial_count": boolean;
  "cohort.density": CohortDensity;
  /**
   * The unit of a period. `null` to read it from the cohort column, which
   * lacks it when a cohort is a group of people, not a period.
   */
  "cohort.period_unit": DatetimeUnit | null;
};

export type CohortColumns = Record<CohortColumnName, DatasetColumn>;

export type CohortCellDetail = {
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
