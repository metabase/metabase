/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-member-access -- FIXME: any-typed values */
import type { EChartsCoreOption } from "echarts/core";

import { dayjs } from "metabase/dayjs";
import { isNotNull } from "metabase/utils/types";
import {
  type BaseCartesianChartModel,
  type ChartDataset,
  type DataKey,
  type HighlightedObject,
  type HoveredObject,
  type SeriesModel,
  X_AXIS_DATA_KEY,
  getDatasetKey,
  getSizeAdjustedSettings,
  isBreakoutSeries,
} from "metabase/viz-core";
import type { RawSeries } from "metabase-types/api";

import { normalizeDimensionValue } from "./events";
import type { CartesianHoveredObject } from "./types";

export { getSizeAdjustedSettings };

type SeriesSelectContext = {
  hasMultipleCards: boolean;
  isDashboard: boolean;
};

/**
 * Whether selecting this series in the legend always opens its question.
 * When false, a breakout series opens drills for its value if it has any, and
 * falls back to opening the question on a dashboard.
 */
export const doesSeriesAlwaysOpenQuestion = (
  seriesModel: SeriesModel,
  { hasMultipleCards, isDashboard }: SeriesSelectContext,
): boolean =>
  hasMultipleCards || (isDashboard && !isBreakoutSeries(seriesModel));

export const getHoveredSeriesDataKey = (
  seriesModels: SeriesModel[],
  hovered: HoveredObject | null | undefined,
): DataKey | null => {
  const seriesIndex = hovered?.index;
  if (seriesIndex == null) {
    return null;
  }

  return seriesModels[seriesIndex]?.dataKey ?? null;
};

export const getHoveredEChartsSeriesDataKeyAndIndex = (
  seriesModels: SeriesModel[],
  option: EChartsCoreOption,
  hovered: HoveredObject | null | undefined,
) => {
  const hoveredSeriesDataKey = getHoveredSeriesDataKey(seriesModels, hovered);

  const seriesOptions = Array.isArray(option?.series)
    ? option?.series
    : [option?.series].filter(isNotNull);

  // ECharts series contain goal line, trend lines, and timeline events so the series index
  // is different from one in chartModel.seriesModels
  const hoveredEChartsSeriesIndex = seriesOptions.findIndex(
    (series) => series.id === hoveredSeriesDataKey,
  );

  return { hoveredSeriesDataKey, hoveredEChartsSeriesIndex };
};

export const getHoveredFromHighlighted = (
  highlighted: HighlightedObject,
  rawSeries: RawSeries,
  chartModel: BaseCartesianChartModel,
): CartesianHoveredObject | null => {
  if (!highlighted.dimensions || rawSeries.length === 0) {
    return null;
  }

  const cardId = highlighted.cardId ?? rawSeries[0].card.id;
  const rawSeriesIndex = rawSeries.findIndex((s) => s.card.id === cardId);
  const cardColumns = chartModel.cardsColumns[rawSeriesIndex];

  if (!cardColumns) {
    return null;
  }

  const metricColumn =
    "metric" in cardColumns
      ? cardColumns.metric.column
      : cardColumns.metrics.length === 1
        ? cardColumns.metrics[0].column
        : cardColumns.metrics.find(
            (m) => m.column.name === highlighted.columnName,
          )?.column;

  if (!metricColumn) {
    return null;
  }

  const breakoutColumn =
    "breakout" in cardColumns ? cardColumns.breakout.column : null;
  const highlightedBreakoutDimension = highlighted.dimensions?.find(
    (d) => d.columnName === breakoutColumn?.name,
  );

  if (breakoutColumn && !highlightedBreakoutDimension) {
    return null;
  }

  const breakoutValue = highlightedBreakoutDimension?.value;

  const seriesDataKey = getDatasetKey(metricColumn, cardId, breakoutValue);
  const seriesIndex = chartModel.seriesModels.findIndex(
    (s) => s.dataKey === seriesDataKey,
  );

  if (seriesIndex === -1) {
    return null;
  }

  const highlightedXAxisDimension = highlighted.dimensions.find(
    (d) => d.columnName === cardColumns.dimension.column.name,
  );

  if (!highlightedXAxisDimension) {
    return null;
  }

  const datumIndex = chartModel.dataset.findIndex((d) => {
    return (
      normalizeDimensionValue(
        cardColumns.dimension.column,
        d[X_AXIS_DATA_KEY],
      ) === highlightedXAxisDimension.value
    );
  });

  if (datumIndex === -1) {
    return null;
  }

  return {
    index: seriesIndex,
    datumIndex,
    shouldShowTooltip: highlighted.shouldShowTooltip,
  };
};

export const getDataSeriesEChartsIndices = (
  seriesModels: SeriesModel[],
  option: EChartsCoreOption,
): number[] => {
  const seriesOptions = Array.isArray(option?.series)
    ? option.series
    : [option?.series].filter(isNotNull);

  const visibleDataKeys = new Set(
    seriesModels.filter((series) => series.visible).map((s) => s.dataKey),
  );

  return seriesOptions.flatMap((series, index) =>
    visibleDataKeys.has(series.id) ? [index] : [],
  );
};

export const getClosestDatumIndex = (
  dataset: ChartDataset,
  date: string,
): number => {
  const target = dayjs.utc(date).valueOf();
  if (Number.isNaN(target)) {
    return -1;
  }

  return dataset.reduce(
    (best, datum, index) => {
      const value = datum[X_AXIS_DATA_KEY];
      const canParse =
        typeof value === "string" ||
        typeof value === "number" ||
        value instanceof Date;
      const timestamp = canParse ? dayjs.utc(value).valueOf() : NaN;

      if (Number.isNaN(timestamp)) {
        return best;
      }
      const diff = Math.abs(timestamp - target);
      return diff < best.diff ? { index, diff } : best;
    },
    { index: -1, diff: Infinity },
  ).index;
};

const ZRENDER_CLIP_PATH_PREFIX = "url(#zr";

/**
 * Moves the clip path of each clipped series group in a chart's SVG onto the
 * group's children, which keeps the series clipped to the plot area. A group
 * with a transformed child keeps its clip path: a transform would move the
 * child's clip path with it.
 */
export function moveClipPathsToGroupChildren(svg: SVGSVGElement) {
  svg.querySelectorAll("g").forEach((group) => {
    // zrender sets the attribute again when the clip path of a group changes
    const clipPath = group.getAttribute("clip-path") ?? group.dataset.clipPath;
    if (!clipPath?.startsWith(ZRENDER_CLIP_PATH_PREFIX)) {
      return;
    }
    const children = Array.from(group.children);
    if (children.some((child) => child.hasAttribute("transform"))) {
      group.setAttribute("clip-path", clipPath);
      return;
    }
    // zrender can put a new child into a group later, so the group keeps its
    // clip path to give to that child
    group.dataset.clipPath = clipPath;
    group.removeAttribute("clip-path");
    children.forEach((child) => child.setAttribute("clip-path", clipPath));
  });
}
