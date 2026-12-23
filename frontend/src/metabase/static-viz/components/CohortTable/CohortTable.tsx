import type { ComponentProps, ReactNode } from "react";
import { t } from "ttag";
import _ from "underscore";

import { STATIC_CARTESIAN_CHART_SIZE } from "metabase/static-viz/lib/utils";
import { memoize } from "metabase/utils/memoize";
import type {
  CohortCell,
  CohortRow,
} from "metabase/visualizations/visualizations/CohortTable/types";
import {
  createColumnSettingsGetter,
  formatCellValue,
  formatCohortLabel,
  formatInitialCount,
  formatPeriodHeader,
  getCellTextColor,
  getCellTint,
  getCellValue,
  getCohortSettings,
  getPeriodUnit,
  getRenderableCohortColumns,
  getScaleMaxes,
  pivotCohorts,
} from "metabase/visualizations/visualizations/CohortTable/utils";
import { truncateText } from "metabase/viz-core";
import { isDate } from "metabase-lib/v1/types/utils/isa";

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
const WIDEST_PERCENT = "99.9%";

const TableText = (props: ComponentProps<typeof Text>) => (
  <Text verticalAnchor="middle" fontSize={FONT_SIZE} {...props} />
);

type TableSvgProps = {
  width: number;
  height: number;
  watermarkColor: string | null;
  children: ReactNode;
};

const TableSvg = ({
  width,
  height,
  watermarkColor,
  children,
}: TableSvgProps) => (
  <svg xmlns="http://www.w3.org/2000/svg" width={width} height={height}>
    {children}
    {watermarkColor !== null && (
      <Watermark
        x="0"
        y="0"
        height={height}
        width={width}
        preserveAspectRatio="xMidYMid slice"
        fill={watermarkColor}
        opacity={0.2}
      />
    )}
  </svg>
);

type EmptyTableProps = {
  width: number;
  height: number | undefined;
  color: string;
  watermarkColor: string | null;
};

const EmptyTable = ({
  width,
  height = PADDING * 2 + ROW_HEIGHT * 2,
  color,
  watermarkColor,
}: EmptyTableProps) => (
  <TableSvg width={width} height={height} watermarkColor={watermarkColor}>
    <TableText x={width / 2} y={height / 2} textAnchor="middle" fill={color}>
      {t`No results`}
    </TableText>
  </TableSvg>
);

type ColumnPositions = {
  labelX: number;
  initialCountCenterX: number | null;
  periodWidth: number;
};

type HeaderRowProps = {
  positions: ColumnPositions;
  cohortHeader: string;
  initialCountHeader: string;
  periodHeaders: readonly { text: string; x: number }[];
  color: string;
};

const HeaderRow = ({
  positions,
  cohortHeader,
  initialCountHeader,
  periodHeaders,
  color,
}: HeaderRowProps) => {
  const textProps = {
    y: PADDING + ROW_HEIGHT / 2,
    fontWeight: HEADER_FONT_WEIGHT,
    fill: color,
  };
  return (
    <g>
      <TableText {...textProps} x={positions.labelX}>
        {cohortHeader}
      </TableText>
      {positions.initialCountCenterX !== null && (
        <TableText
          {...textProps}
          x={positions.initialCountCenterX}
          textAnchor="middle"
        >
          {initialCountHeader}
        </TableText>
      )}
      {periodHeaders.map(({ text, x }) => (
        <TableText
          key={text}
          {...textProps}
          x={x + positions.periodWidth / 2}
          textAnchor="middle"
        >
          {text}
        </TableText>
      ))}
    </g>
  );
};

type CellView = {
  offset: number;
  x: number;
  text: string;
  tint: number;
  textColor: string;
};

type CohortRowViewProps = {
  positions: ColumnPositions;
  y: number;
  label: string;
  initialCount: string;
  cells: readonly CellView[];
  baseColor: string;
  textColor: string;
};

const CohortRowView = ({
  positions,
  y,
  label,
  initialCount,
  cells,
  baseColor,
  textColor,
}: CohortRowViewProps) => {
  const textY = y + ROW_HEIGHT / 2;
  return (
    <g>
      <TableText x={positions.labelX} y={textY} fill={textColor}>
        {label}
      </TableText>
      {positions.initialCountCenterX !== null && (
        <TableText
          x={positions.initialCountCenterX}
          y={textY}
          textAnchor="middle"
          fill={textColor}
        >
          {initialCount}
        </TableText>
      )}
      {cells.map((cell) => (
        <g key={cell.offset}>
          <rect
            x={cell.x}
            y={y}
            width={positions.periodWidth}
            height={ROW_HEIGHT}
            rx={CELL_RADIUS}
            fill={baseColor}
            fillOpacity={cell.tint}
          />
          <TableText
            x={cell.x + positions.periodWidth / 2}
            y={textY}
            textAnchor="middle"
            fontWeight={CELL_FONT_WEIGHT}
            fill={cell.textColor}
          >
            {cell.text}
          </TableText>
        </g>
      ))}
    </g>
  );
};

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
  const { getColor } = renderingContext;
  const columns = getRenderableCohortColumns(data.cols);
  const cohortSettings = getCohortSettings(settings);
  const valueFormat = cohortSettings["cohort.value_format"];
  const periodUnit = cohortSettings["cohort.period_unit"];
  const getColumnSettings = createColumnSettingsGetter(settings);
  // The rasterizer can't parse the hsla() of the default color, so it goes
  // through the context, which gives hex.
  const baseColor = getColor(cohortSettings["cohort.color"]);
  const secondaryColor = getColor("text-secondary");
  const surfaceColor = getColor("background_page-primary");
  const watermarkColor = hasDevWatermark ? secondaryColor : null;

  const getFontStyle = (weight: number) => ({
    size: FONT_SIZE,
    weight,
    family: renderingContext.fontFamily,
  });
  const measure = (text: string, weight: number) =>
    renderingContext.measureText(text, getFontStyle(weight));
  const getWidestWidth = (texts: readonly string[], weight: number) =>
    Math.max(0, ...texts.map((text) => measure(text, weight)));
  const fitText = (text: string, maxWidth: number) =>
    truncateText(
      text,
      maxWidth,
      renderingContext.measureText,
      getFontStyle(TEXT_FONT_WEIGHT),
    );

  const grid = pivotCohorts(data, []);
  if (grid.rows.length === 0) {
    return (
      <EmptyTable
        width={width}
        height={fitWithinBounds ? height : undefined}
        color={secondaryColor}
        watermarkColor={watermarkColor}
      />
    );
  }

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
  const getPeriodHeader = (offset: number) =>
    formatPeriodHeader(columns, offset, periodUnit);
  const getCellText = (cell: CohortCell) =>
    formatCellValue(cell, valueFormat, columns, getColumnSettings);
  const getWidestCellText = () =>
    valueFormat === "counts"
      ? getCellText(
          grid.rows
            .flatMap((row) => [...row.cells.values()])
            .reduce((largest, cell) =>
              cell.retained > largest.retained ? cell : largest,
            ),
        )
      : WIDEST_PERCENT;
  const cellTextWidth = measure(getWidestCellText(), CELL_FONT_WEIGHT);

  // The Cohorts query gives a table its cohorts by date newest first, so the
  // first rows are the latest cohorts.
  const keepsLatestCohorts = isDate(columns.cohort);
  const getShown = memoize((cohortCount: number) => {
    const rowIndexes = _.range(cohortCount);
    return {
      rowIndexes,
      // The latest cohorts haven't reached the last periods of the earlier ones.
      offsets: grid.offsets.filter((offset) =>
        rowIndexes.some((rowIndex) => grid.rows[rowIndex].cells.has(offset)),
      ),
    };
  });

  const initialCountWidth = cohortSettings["cohort.show_initial_count"]
    ? Math.max(
        measure(initialCountHeader, HEADER_FONT_WEIGHT),
        getWidestWidth(initialCounts, TEXT_FONT_WEIGHT),
      ) +
      CELL_PADDING * 2
    : null;
  const layout = getCohortTableLayout({
    cohortCount: grid.rows.length,
    getPeriodWidths: (cohortCount) =>
      getShown(cohortCount).offsets.map((offset) =>
        Math.max(
          MIN_PERIOD_WIDTH,
          Math.max(
            measure(getPeriodHeader(offset), HEADER_FONT_WEIGHT),
            cellTextWidth,
          ) +
            PERIOD_CELL_PADDING * 2,
        ),
      ),
    labelWidth:
      Math.min(
        Math.max(
          measure(cohortHeader, HEADER_FONT_WEIGHT),
          getWidestWidth(labels, TEXT_FONT_WEIGHT),
        ),
        MAX_LABEL_WIDTH,
      ) +
      CELL_PADDING * 2,
    initialCountWidth,
    width,
    height,
    fitWithinBounds,
  });
  const shown = getShown(layout.cohortCount);
  const offsets = shown.offsets.slice(0, layout.periodCount);

  const initialCountX = PADDING + layout.labelWidth + GAP;
  const hasInitialCount = layout.hasInitialCount && initialCountWidth !== null;
  const periodsX =
    initialCountX + (hasInitialCount ? initialCountWidth + GAP : 0);
  const getPeriodX = (index: number) =>
    periodsX + index * (layout.periodWidth + GAP);
  const positions: ColumnPositions = {
    labelX: PADDING + CELL_PADDING,
    initialCountCenterX: hasInitialCount
      ? initialCountX + initialCountWidth / 2
      : null,
    periodWidth: layout.periodWidth,
  };

  const getCells = (row: CohortRow): CellView[] =>
    offsets.flatMap((offset, index) => {
      const cell = row.cells.get(offset);
      if (cell === undefined) {
        return [];
      }
      const tint = getCellTint(
        getCellValue(cell, valueFormat),
        scaleMaxes.get(offset) ?? 0,
      );
      return [
        {
          offset,
          x: getPeriodX(index),
          text: getCellText(cell),
          tint,
          textColor: getCellTextColor(tint, baseColor, surfaceColor, getColor),
        },
      ];
    });

  return (
    <TableSvg
      width={width}
      height={layout.height}
      watermarkColor={watermarkColor}
    >
      <HeaderRow
        positions={positions}
        cohortHeader={cohortHeader}
        initialCountHeader={initialCountHeader}
        periodHeaders={offsets.map((offset, index) => ({
          text: getPeriodHeader(offset),
          x: getPeriodX(index),
        }))}
        color={secondaryColor}
      />
      {shown.rowIndexes.map((rowIndex, index) => (
        <CohortRowView
          key={rowIndex}
          positions={positions}
          y={PADDING + ROW_HEIGHT + GAP + index * (ROW_HEIGHT + GAP)}
          label={fitText(
            labels[rowIndex],
            layout.labelWidth - CELL_PADDING * 2,
          )}
          initialCount={initialCounts[rowIndex]}
          cells={getCells(grid.rows[rowIndex])}
          baseColor={baseColor}
          textColor={secondaryColor}
        />
      ))}
      {layout.hasNote && (
        <TableText
          x={width / 2}
          y={layout.height - PADDING - NOTE_HEIGHT / 2}
          textAnchor="middle"
          fill={secondaryColor}
        >
          {fitText(
            getCohortTableNote({
              cohorts: { shown: layout.cohortCount, total: grid.rows.length },
              periods: { shown: offsets.length, total: shown.offsets.length },
              keepsLatestCohorts,
              periodUnit: getPeriodUnit(columns, periodUnit),
            }),
            width - PADDING * 2,
          )}
        </TableText>
      )}
    </TableSvg>
  );
};
