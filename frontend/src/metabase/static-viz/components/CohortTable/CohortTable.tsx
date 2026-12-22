import { t } from "ttag";

import { measureTextWidth } from "metabase/static-viz/lib/text";
import { STATIC_CARTESIAN_CHART_SIZE } from "metabase/static-viz/lib/utils";
import type {
  CohortCell,
  CohortGrid,
} from "metabase/visualizations/visualizations/CohortTable/types";
import {
  formatCellValue,
  formatCohortLabel,
  formatInitialCount,
  formatPeriodHeader,
  getCellColors,
  getCellTint,
  getCellValue,
  getCohortColumns,
  getCohortSettings,
  getScaleMaxes,
  pivotCohorts,
} from "metabase/visualizations/visualizations/CohortTable/utils";
import { truncateText } from "metabase/viz-core";
import { isDate } from "metabase-lib/v1/types/utils/isa";
import type { ColumnSettings, DatasetColumn } from "metabase-types/api";

import Watermark from "../../watermark.svg?component";
import type { StaticChartProps } from "../StaticVisualization/types";
import { Text } from "../Text";

import {
  CELL_PADDING,
  FONT_SIZE,
  GAP,
  MAX_LABEL_WIDTH,
  MIN_PERIOD_WIDTH,
  NOTE_HEIGHT,
  PADDING,
  PERIOD_CELL_PADDING,
  ROW_HEIGHT,
  getCohortTableLayout,
  getCohortTableNote,
} from "./layout";

const HEADER_FONT_WEIGHT = 700;
const TEXT_FONT_WEIGHT = 400;
const CELL_FONT_WEIGHT = 500;
const CELL_RADIUS = 2;
const FONT_FAMILY = "Lato";
const WIDEST_PERCENT = "99.9%";

const getLargestCell = (grid: CohortGrid) =>
  grid.rows
    .flatMap((row) => [...row.cells.values()])
    .reduce<CohortCell | undefined>(
      (largest, cell) =>
        largest === undefined || cell.retained > largest.retained
          ? cell
          : largest,
      undefined,
    );

const getWidestWidth = (texts: readonly string[], weight: number) =>
  Math.max(
    0,
    ...texts.map((text) => measureTextWidth(text, FONT_SIZE, weight)),
  );

export const CohortTable = ({
  rawSeries,
  settings,
  renderingContext,
  width = STATIC_CARTESIAN_CHART_SIZE.width,
  height,
  fitWithinBounds = false,
  hasDevWatermark = false,
}: StaticChartProps) => {
  const [{ data }] = rawSeries;
  const columns = getCohortColumns(data.cols);
  if (columns === null) {
    throw new Error("The cohort table needs the cohort columns");
  }
  const cohortSettings = getCohortSettings(settings);
  const valueFormat = cohortSettings["cohort.value_format"];
  // The rasterizer can't parse the hsla() of the default color and of the
  // cells' text colors, so both go through the context, which gives hex.
  const baseColor = renderingContext.getColor(cohortSettings["cohort.color"]);
  const showInitialCount = cohortSettings["cohort.show_initial_count"];
  const periodUnit = cohortSettings["cohort.period_unit"];
  const getColumnSettings = (column: DatasetColumn): ColumnSettings =>
    settings.column?.(column) ?? { column };

  const grid = pivotCohorts(data, []);
  const scaleMaxes = getScaleMaxes(
    grid,
    valueFormat,
    cohortSettings["cohort.color_scale"],
  );
  const cohortHeader = t`Cohort`;
  const initialCountHeader = t`Initial count`;
  const labels = grid.rows.map((row) =>
    formatCohortLabel(row, columns, getColumnSettings),
  );
  const initialCounts = grid.rows.map((row) =>
    formatInitialCount(row, columns, getColumnSettings),
  );
  const largestCell = getLargestCell(grid);
  const widestCellText =
    valueFormat === "counts" && largestCell !== undefined
      ? formatCellValue(largestCell, valueFormat, columns, getColumnSettings)
      : WIDEST_PERCENT;

  const labelWidth =
    Math.min(
      Math.max(
        getWidestWidth([cohortHeader], HEADER_FONT_WEIGHT),
        getWidestWidth(labels, TEXT_FONT_WEIGHT),
      ),
      MAX_LABEL_WIDTH,
    ) +
    CELL_PADDING * 2;
  const initialCountWidth = showInitialCount
    ? Math.max(
        getWidestWidth([initialCountHeader], HEADER_FONT_WEIGHT),
        getWidestWidth(initialCounts, TEXT_FONT_WEIGHT),
      ) +
      CELL_PADDING * 2
    : 0;
  const leadWidth =
    labelWidth + GAP + (showInitialCount ? initialCountWidth + GAP : 0);

  // Cohorts in time order keep their latest ones. A breakout's groups have no
  // such order, so they keep their first.
  const keepsLatestCohorts = isDate(columns.cohort);
  const getShownRowIndexes = (count: number) =>
    Array.from(
      { length: count },
      (_, index) => (keepsLatestCohorts ? grid.rows.length - count : 0) + index,
    );
  // The latest cohorts haven't reached the last periods of the earlier ones.
  const getShownOffsets = (rowIndexes: readonly number[]) =>
    grid.offsets.filter((offset) =>
      rowIndexes.some((rowIndex) => grid.rows[rowIndex].cells.has(offset)),
    );
  const getPeriodHeader = (offset: number) =>
    formatPeriodHeader(columns, offset, periodUnit);
  const cellTextWidth = getWidestWidth([widestCellText], CELL_FONT_WEIGHT);

  const layout = getCohortTableLayout({
    cohortCount: grid.rows.length,
    getPeriodWidths: (count) =>
      getShownOffsets(getShownRowIndexes(count)).map(
        (offset) =>
          Math.max(
            MIN_PERIOD_WIDTH - PERIOD_CELL_PADDING * 2,
            getWidestWidth([getPeriodHeader(offset)], HEADER_FONT_WEIGHT),
            cellTextWidth,
          ) +
          PERIOD_CELL_PADDING * 2,
      ),
    leadWidth,
    width,
    height,
    fitWithinBounds,
  });
  const { periodWidth } = layout;
  const rowIndexes = getShownRowIndexes(layout.cohortCount);
  const reachedOffsets = getShownOffsets(rowIndexes);
  const offsets = reachedOffsets.slice(0, layout.periodCount);
  const note = getCohortTableNote({
    cohorts: { shown: layout.cohortCount, total: grid.rows.length },
    periods: { shown: offsets.length, total: reachedOffsets.length },
    keepsLatestCohorts,
    periodUnit: periodUnit ?? columns.cohort.unit,
  });

  const fitText = (text: string, maxWidth: number) =>
    truncateText(text, maxWidth, renderingContext.measureText, {
      size: FONT_SIZE,
      weight: TEXT_FONT_WEIGHT,
      family: FONT_FAMILY,
    });

  const secondaryColor = renderingContext.getColor("text-secondary");
  const surfaceColor = renderingContext.getColor("background_page-primary");
  const initialCountX = PADDING + labelWidth + GAP;
  const periodsX = PADDING + leadWidth;
  const getPeriodX = (index: number) => periodsX + index * (periodWidth + GAP);
  const getRowY = (index: number) =>
    PADDING + ROW_HEIGHT + GAP + index * (ROW_HEIGHT + GAP);
  const headerY = PADDING + ROW_HEIGHT / 2;

  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      width={width}
      height={layout.height}
      fontFamily={FONT_FAMILY}
      fontSize={FONT_SIZE}
    >
      <Text
        x={PADDING + CELL_PADDING}
        y={headerY}
        verticalAnchor="middle"
        fontSize={FONT_SIZE}
        fontWeight={HEADER_FONT_WEIGHT}
        fill={secondaryColor}
      >
        {cohortHeader}
      </Text>
      {showInitialCount && (
        <Text
          x={initialCountX + initialCountWidth / 2}
          y={headerY}
          textAnchor="middle"
          verticalAnchor="middle"
          fontSize={FONT_SIZE}
          fontWeight={HEADER_FONT_WEIGHT}
          fill={secondaryColor}
        >
          {initialCountHeader}
        </Text>
      )}
      {offsets.map((offset, index) => (
        <Text
          key={offset}
          x={getPeriodX(index) + periodWidth / 2}
          y={headerY}
          textAnchor="middle"
          verticalAnchor="middle"
          fontSize={FONT_SIZE}
          fontWeight={HEADER_FONT_WEIGHT}
          fill={secondaryColor}
        >
          {getPeriodHeader(offset)}
        </Text>
      ))}
      {rowIndexes.map((rowIndex, index) => {
        const row = grid.rows[rowIndex];
        const rowY = getRowY(index);
        const textY = rowY + ROW_HEIGHT / 2;
        return (
          <g key={rowIndex}>
            <Text
              x={PADDING + CELL_PADDING}
              y={textY}
              verticalAnchor="middle"
              fontSize={FONT_SIZE}
              fill={secondaryColor}
            >
              {fitText(labels[rowIndex], labelWidth - CELL_PADDING * 2)}
            </Text>
            {showInitialCount && (
              <Text
                x={initialCountX + initialCountWidth / 2}
                y={textY}
                textAnchor="middle"
                verticalAnchor="middle"
                fontSize={FONT_SIZE}
                fill={secondaryColor}
              >
                {initialCounts[rowIndex]}
              </Text>
            )}
            {offsets.map((offset, periodIndex) => {
              const cell = row.cells.get(offset);
              if (cell === undefined) {
                return null;
              }
              const value = getCellValue(cell, valueFormat);
              const max = scaleMaxes.get(offset) ?? 0;
              const x = getPeriodX(periodIndex);
              return (
                <g key={offset}>
                  <rect
                    x={x}
                    y={rowY}
                    width={periodWidth}
                    height={ROW_HEIGHT}
                    rx={CELL_RADIUS}
                    fill={baseColor}
                    fillOpacity={getCellTint(value, max)}
                  />
                  <Text
                    x={x + periodWidth / 2}
                    y={textY}
                    textAnchor="middle"
                    verticalAnchor="middle"
                    fontSize={FONT_SIZE}
                    fontWeight={CELL_FONT_WEIGHT}
                    fill={renderingContext.getColor(
                      getCellColors(value, max, baseColor, surfaceColor).text,
                    )}
                  >
                    {formatCellValue(
                      cell,
                      valueFormat,
                      columns,
                      getColumnSettings,
                    )}
                  </Text>
                </g>
              );
            })}
          </g>
        );
      })}
      {note !== null && (
        <Text
          x={width / 2}
          y={layout.height - PADDING - NOTE_HEIGHT / 2}
          textAnchor="middle"
          verticalAnchor="middle"
          fontSize={FONT_SIZE}
          fill={secondaryColor}
        >
          {fitText(note, width - PADDING * 2)}
        </Text>
      )}
      {hasDevWatermark && (
        <Watermark
          x="0"
          y="0"
          height={layout.height}
          width={width}
          preserveAspectRatio="xMidYMid slice"
          fill={secondaryColor}
          opacity={0.2}
        />
      )}
    </svg>
  );
};
