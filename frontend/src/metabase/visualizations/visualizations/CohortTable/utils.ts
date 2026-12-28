import Color from "color";
import { match } from "ts-pattern";
import { t } from "ttag";

import { alpha, getTextColorForBackground } from "metabase/ui/colors";
import type { ColorGetter } from "metabase/ui/colors/types";
import { getNullDisplayValue } from "metabase/utils/constants";
import { formatNumber } from "metabase/utils/formatting";
import { isEmpty } from "metabase/utils/validate";
import { formatValue } from "metabase/value-formatting";
import type {
  ComputedVisualizationSettings,
  DataPoint,
} from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  ColumnSettings,
  DatasetColumn,
  DatasetData,
  DatetimeUnit,
  RowValue,
} from "metabase-types/api";

import {
  COHORT_COLUMN_NAMES,
  type CohortCell,
  type CohortCellColors,
  type CohortCellDetail,
  type CohortColorScale,
  type CohortColumns,
  type CohortGrid,
  type CohortRow,
  type CohortTableSettings,
  type CohortValueFormat,
} from "./types";

const INITIAL_OFFSET = 0;
const MIN_TINT = 0.06;

type GetColumnSettings = (column: DatasetColumn) => ColumnSettings;

export const getCohortSettings = (settings: ComputedVisualizationSettings) =>
  // The computed settings are typed loosely, but the definition's type requires
  // a default and a check of the stored value for every one of these.
  settings as CohortTableSettings;

export const createColumnSettingsGetter =
  (settings: ComputedVisualizationSettings): GetColumnSettings =>
  (column) =>
    settings.column?.(column) ?? { column };

const getCohortColumnIndexes = (cols: readonly DatasetColumn[]) => {
  const indexOf = (name: string) => cols.findIndex((col) => col.name === name);
  const indexes = {
    cohort: indexOf("cohort"),
    offset: indexOf("offset"),
    cohort_size: indexOf("cohort_size"),
    retained: indexOf("retained"),
  };
  return COHORT_COLUMN_NAMES.every((name) => indexes[name] !== -1)
    ? indexes
    : null;
};

export const getCohortColumns = (
  cols: readonly DatasetColumn[],
): CohortColumns | null => {
  const indexes = getCohortColumnIndexes(cols);
  return (
    indexes && {
      cohort: cols[indexes.cohort],
      offset: cols[indexes.offset],
      cohort_size: cols[indexes.cohort_size],
      retained: cols[indexes.retained],
    }
  );
};

export const getRenderableCohortColumns = (
  cols: readonly DatasetColumn[],
): CohortColumns => {
  const columns = getCohortColumns(cols);
  if (columns === null) {
    const missingColumns = COHORT_COLUMN_NAMES.filter(
      (name) => !cols.some((col) => col.name === name),
    ).join(", ");
    throw new Error(t`The cohort table needs these columns: ${missingColumns}`);
  }
  return columns;
};

const toNumber = (value: RowValue): number | null => {
  const number =
    typeof value === "string" && value.trim() !== "" ? Number(value) : value;
  return typeof number === "number" && Number.isFinite(number) ? number : null;
};

type TooltipColumnIndex = {
  index: number;
  column: DatasetColumn;
};

const getTooltipColumnIndexes = (
  cols: readonly DatasetColumn[],
  tooltipColumns: readonly string[],
): TooltipColumnIndex[] =>
  tooltipColumns.flatMap((name) => {
    const index = cols.findIndex((col) => col.name === name);
    return index === -1 ? [] : [{ index, column: cols[index] }];
  });

const getCellDetails = (
  row: readonly RowValue[],
  tooltipColumnIndexes: readonly TooltipColumnIndex[],
): CohortCellDetail[] =>
  tooltipColumnIndexes.flatMap(({ index, column }) => {
    const value = toNumber(row[index]);
    return value === null ? [] : [{ value, column }];
  });

export const pivotCohorts = (
  data: Pick<DatasetData, "cols" | "rows">,
  tooltipColumns: readonly string[],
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
    const key = JSON.stringify(cohort);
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

export const getCellTint = (value: number, max: number): number => {
  const share = max > 0 ? Math.min(Math.max(value / max, 0), 1) : 0;
  return MIN_TINT + share * (1 - MIN_TINT);
};

export const getCellTextColor = (
  tint: number,
  baseColor: string,
  surfaceColor: string,
  getColor?: ColorGetter,
): string => {
  // The background stays translucent, so the text is picked against what the
  // cell looks like on the surface behind it.
  const visibleColor = Color(surfaceColor).mix(Color(baseColor), tint);
  return getTextColorForBackground(visibleColor.hex(), getColor);
};

export const getCellColors = (
  value: number,
  max: number,
  baseColor: string,
  surfaceColor: string,
): CohortCellColors => {
  const tint = getCellTint(value, max);
  return {
    background: alpha(baseColor, tint),
    text: getCellTextColor(tint, baseColor, surfaceColor),
  };
};

const PERCENT_FRACTION_DIGITS = 1;

const formatColumnValue = (
  value: RowValue,
  column: DatasetColumn,
  getColumnSettings: GetColumnSettings,
): string => String(formatValue(value, getColumnSettings(column)) ?? "");

export const formatCohortLabel = (
  row: CohortRow,
  columns: CohortColumns,
  getColumnSettings: GetColumnSettings,
): string =>
  isEmpty(row.cohort)
    ? getNullDisplayValue()
    : formatColumnValue(row.cohort, columns.cohort, getColumnSettings);

export const formatInitialCount = (
  row: CohortRow,
  columns: CohortColumns,
  getColumnSettings: GetColumnSettings,
): string =>
  row.initialCount === null
    ? ""
    : formatColumnValue(
        row.initialCount,
        columns.cohort_size,
        getColumnSettings,
      );

export const getPeriodUnit = (
  columns: CohortColumns,
  periodUnit: DatetimeUnit | null,
): DatetimeUnit | undefined => periodUnit ?? columns.cohort.unit;

export const formatPeriodHeader = (
  columns: CohortColumns,
  offset: number,
  periodUnit: DatetimeUnit | null,
): string => {
  const unit = getPeriodUnit(columns, periodUnit);
  if (unit === undefined) {
    return String(offset);
  }
  // A whole phrase per unit, since a translation can't be made of placeholders alone.
  return match(unit)
    .with("minute", () => t`Minute ${offset}`)
    .with("hour", () => t`Hour ${offset}`)
    .with("day", () => t`Day ${offset}`)
    .with("week", () => t`Week ${offset}`)
    .with("month", () => t`Month ${offset}`)
    .with("quarter", () => t`Quarter ${offset}`)
    .with("year", () => t`Year ${offset}`)
    .otherwise(() => `${Lib.describeTemporalUnit(unit)} ${offset}`);
};

export const formatCellValue = (
  cell: CohortCell,
  format: CohortValueFormat,
  columns: CohortColumns,
  getColumnSettings: GetColumnSettings,
): string => {
  if (format === "counts") {
    return formatColumnValue(
      cell.retained,
      columns.retained,
      getColumnSettings,
    );
  }
  return formatNumber(getCellValue(cell, "percent"), {
    number_style: "percent",
    maximumFractionDigits: PERCENT_FRACTION_DIGITS,
    number_separators: getColumnSettings(columns.retained).number_separators,
  });
};

export const getCellClickObject = (
  row: CohortRow,
  cell: CohortCell,
  columns: CohortColumns,
): Lib.ClickObject => {
  const dimensions = [
    { column: columns.cohort, value: row.cohort },
    { column: columns.offset, value: cell.offset },
  ];
  return {
    value: cell.retained,
    column: columns.retained,
    dimensions,
    data: [
      ...dimensions.map(({ column, value }) => ({ col: column, value })),
      { col: columns.retained, value: cell.retained },
    ],
  };
};

type CellTooltipOpts = {
  row: CohortRow;
  cell: CohortCell;
  columns: CohortColumns;
  periodHeader: string;
  cellText: string;
  getColumnSettings: GetColumnSettings;
};

export const getCellTooltipData = ({
  row,
  cell,
  columns,
  periodHeader,
  cellText,
  getColumnSettings,
}: CellTooltipOpts): DataPoint[] => [
  { key: t`Cohort`, value: row.cohort, col: columns.cohort },
  { key: periodHeader, value: cellText, col: null },
  ...cell.details.map(({ value, column }) => ({
    key: getColumnSettings(column).column_title ?? column.display_name,
    value,
    col: column,
  })),
];
