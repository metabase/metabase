import Color from "color";

import { alpha } from "metabase/ui/colors";
import type { DatasetColumn, DatasetData, RowValue } from "metabase-types/api";

import {
  COHORT_COLUMN_NAMES,
  type CohortCell,
  type CohortCellColors,
  type CohortCellDetail,
  type CohortColorScale,
  type CohortColumnIndexes,
  type CohortGrid,
  type CohortTooltipColumn,
  type CohortValueFormat,
} from "./types";

const INITIAL_OFFSET = 0;
const MIN_TINT = 0.06;
const LIGHT_TEXT_THRESHOLD = 0.55;

export const getCohortColumnIndexes = (
  cols: readonly DatasetColumn[],
): CohortColumnIndexes | null => {
  const indexOf = (name: string) => cols.findIndex((col) => col.name === name);
  const indexes: CohortColumnIndexes = {
    cohort: indexOf("cohort"),
    offset: indexOf("offset"),
    cohort_size: indexOf("cohort_size"),
    retained: indexOf("retained"),
  };
  return COHORT_COLUMN_NAMES.every((name) => indexes[name] !== -1)
    ? indexes
    : null;
};

const toNumber = (value: RowValue): number | null => {
  const number =
    typeof value === "string" && value.trim() !== "" ? Number(value) : value;
  return typeof number === "number" && Number.isFinite(number) ? number : null;
};

type TooltipColumnIndex = {
  title: string;
  index: number;
  column: DatasetColumn;
};

const getTooltipColumnIndexes = (
  cols: readonly DatasetColumn[],
  tooltipColumns: readonly CohortTooltipColumn[],
): TooltipColumnIndex[] =>
  tooltipColumns.flatMap(({ name, title }) => {
    const index = cols.findIndex((col) => col.name === name);
    return index === -1 ? [] : [{ title, index, column: cols[index] }];
  });

const getCellDetails = (
  row: readonly RowValue[],
  tooltipColumnIndexes: readonly TooltipColumnIndex[],
): CohortCellDetail[] =>
  tooltipColumnIndexes.flatMap(({ title, index, column }) => {
    const value = toNumber(row[index]);
    return value === null ? [] : [{ title, value, column }];
  });

export const pivotCohorts = (
  data: Pick<DatasetData, "cols" | "rows">,
  tooltipColumns: readonly CohortTooltipColumn[] = [],
): CohortGrid => {
  const indexes = getCohortColumnIndexes(data.cols);
  if (indexes === null) {
    return { rows: [], offsets: [] };
  }
  const tooltipColumnIndexes = getTooltipColumnIndexes(
    data.cols,
    tooltipColumns,
  );
  const cellsByCohort = new Map<
    string,
    { cohort: RowValue; cells: Map<number, CohortCell> }
  >();
  for (const row of data.rows) {
    const offset = toNumber(row[indexes.offset]);
    const retained = toNumber(row[indexes.retained]);
    const size = toNumber(row[indexes.cohort_size]);
    if (offset === null || retained === null || size === null) {
      continue;
    }
    const cohort = row[indexes.cohort];
    const key = String(cohort);
    const entry = cellsByCohort.get(key) ?? { cohort, cells: new Map() };
    entry.cells.set(offset, {
      offset,
      retained,
      size,
      details: getCellDetails(row, tooltipColumnIndexes),
    });
    cellsByCohort.set(key, entry);
  }
  const rows = [...cellsByCohort.values()].map(({ cohort, cells }) => ({
    cohort,
    initialCount: cells.get(INITIAL_OFFSET)?.size ?? null,
    cells,
  }));
  const offsets = [
    ...new Set(rows.flatMap((row) => [...row.cells.keys()])),
  ].sort((a, b) => a - b);
  return { rows, offsets };
};

export const getCellValue = (
  cell: CohortCell,
  format: CohortValueFormat,
): number => {
  if (format === "counts") {
    return cell.retained;
  }
  return cell.size > 0 ? cell.retained / cell.size : 0;
};

export const getScaleMaxes = (
  grid: CohortGrid,
  format: CohortValueFormat,
  scale: CohortColorScale,
): Map<number, number> => {
  const getColumnMax = (offset: number) =>
    Math.max(
      0,
      ...grid.rows.flatMap((row) => {
        const cell = row.cells.get(offset);
        return cell === undefined ? [] : [getCellValue(cell, format)];
      }),
    );
  const columnMaxes = new Map(
    grid.offsets.map((offset) => [offset, getColumnMax(offset)]),
  );
  if (scale === "column") {
    return columnMaxes;
  }
  // A percent is shaded against 100%, not against the table's largest percent.
  const tableMax =
    format === "percent" ? 1 : Math.max(0, ...columnMaxes.values());
  return new Map(grid.offsets.map((offset) => [offset, tableMax]));
};

export const getCellColors = (
  value: number,
  max: number,
  baseColor: string,
): CohortCellColors => {
  const share = max > 0 ? Math.min(Math.max(value / max, 0), 1) : 0;
  return {
    background: alpha(baseColor, MIN_TINT + share * (1 - MIN_TINT)),
    isLightText: share > LIGHT_TEXT_THRESHOLD && Color(baseColor).isDark(),
  };
};
