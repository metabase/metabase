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

const SVG_NAMESPACE = "http://www.w3.org/2000/svg";
const ZRENDER_ID_PREFIX = "zr";
const COPY_ID_PREFIX = "mb-";
const COPIES_ATTRIBUTE = "data-clip-path-copies";

function getCopiesDefs(svg: SVGSVGElement) {
  const existing = Array.from(svg.children).find((child) =>
    child.hasAttribute(COPIES_ATTRIBUTE),
  );
  if (existing) {
    return existing;
  }
  const defs = document.createElementNS(SVG_NAMESPACE, "defs");
  defs.setAttribute(COPIES_ATTRIBUTE, "");
  svg.appendChild(defs);
  return defs;
}

function syncAttributes(source: Element, target: Element, skip: string[]) {
  Array.from(target.attributes).forEach(({ name }) => {
    if (!skip.includes(name) && !source.hasAttribute(name)) {
      target.removeAttribute(name);
    }
  });
  Array.from(source.attributes).forEach(({ name, value }) => {
    if (!skip.includes(name) && target.getAttribute(name) !== value) {
      target.setAttribute(name, value);
    }
  });
}

function syncCopy(source: Element, copy: Element) {
  syncAttributes(source, copy, ["id"]);
  const sourceChildren = Array.from(source.children);
  const copyChildren = Array.from(copy.children);
  const hasSameChildTags =
    sourceChildren.length === copyChildren.length &&
    sourceChildren.every(
      (child, index) => child.tagName === copyChildren[index].tagName,
    );
  if (hasSameChildTags) {
    sourceChildren.forEach((child, index) =>
      syncAttributes(child, copyChildren[index], []),
    );
  } else {
    copy.replaceChildren(
      ...sourceChildren.map((child) => child.cloneNode(true)),
    );
  }
}

/**
 * Points every reference to a zrender clip path in `svg` (`clip-path` of
 * `url(#zr…)`) at a copy of that clip path, and brings the copies up to date
 * with zrender's clip paths. The copies live in a `defs` element of `svg` that
 * zrender does not manage. A copy is updated in place, and replaced only when
 * its source's children change in number or kind; copies of removed clip paths
 * are deleted. Call it after every render: zrender sets a reference back to
 * its own clip path when the clip path of an element changes.
 */
export function redirectClipPathsToCopies(svg: SVGSVGElement) {
  const copies = getCopiesDefs(svg);
  const copiesById = new Map(
    Array.from(copies.children).map((copy) => [copy.id, copy]),
  );
  const sourceIds = new Set<string>();
  svg.querySelectorAll("clipPath").forEach((source) => {
    if (copies.contains(source) || !source.id.startsWith(ZRENDER_ID_PREFIX)) {
      return;
    }
    sourceIds.add(source.id);
    const copyId = COPY_ID_PREFIX + source.id;
    let copy = copiesById.get(copyId);
    if (!copy) {
      copy = document.createElementNS(SVG_NAMESPACE, "clipPath");
      copy.id = copyId;
      copies.appendChild(copy);
    }
    syncCopy(source, copy);
  });
  copiesById.forEach((copy, copyId) => {
    if (!sourceIds.has(copyId.slice(COPY_ID_PREFIX.length))) {
      copy.remove();
    }
  });
  svg.querySelectorAll("[clip-path]").forEach((element) => {
    const reference = element.getAttribute("clip-path");
    if (reference?.startsWith(`url(#${ZRENDER_ID_PREFIX}`)) {
      element.setAttribute(
        "clip-path",
        `url(#${COPY_ID_PREFIX}${reference.slice("url(#".length, -1)})`,
      );
    }
  });
}
