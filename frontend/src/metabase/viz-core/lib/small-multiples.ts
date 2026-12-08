import { t } from "ttag";

import { isDate, isNumeric } from "metabase-lib/v1/types/utils/isa";
import type {
  DatasetColumn,
  RawSeries,
  RowValue,
  RowValues,
  SingleSeries,
  VisualizationSettings,
} from "metabase-types/api";

import { getCartesianChartModel } from "../echarts/cartesian/model";
import { getLegendItems } from "../echarts/cartesian/model/legend";
import { formatBreakoutValue } from "../echarts/cartesian/model/series";
import type { LegendItem } from "../echarts/cartesian/model/types";
import { getScatterPlotModel } from "../echarts/cartesian/scatter/model";
import { getWaterfallChartModel } from "../echarts/cartesian/waterfall/model";
import type { ComputedVisualizationSettings } from "../types";
import type { RenderingContext } from "../types/rendering";

import { isCartesianChart } from "./registry";
import { extractRemappings } from "./remapping";

export const MAX_SMALL_MULTIPLES = 20;

export type SmallMultiple = {
  label: string;
  value: RowValue;
  series: RawSeries;
};

export type SmallMultiples = {
  column: DatasetColumn;
  charts: SmallMultiple[];
  groupCount: number;
};

export const getSmallMultiplesColumn = (
  settings: VisualizationSettings,
): string | null => {
  const column = settings["small_multiples.column"];
  return typeof column === "string" && column !== "" ? column : null;
};

const compareAxisValues = (a: RowValue, b: RowValue): number => {
  if (a === null || b === null) {
    return Number(a === null) - Number(b === null);
  }
  if (typeof a === "number" && typeof b === "number") {
    return a - b;
  }
  const [left, right] = [String(a), String(b)];
  if (left === right) {
    return 0;
  }
  return left < right ? -1 : 1;
};

const groupRows = <Key>(
  rows: RowValues[],
  getKey: (row: RowValues) => Key,
): Map<Key, RowValues[]> => {
  const groups = new Map<Key, RowValues[]>();
  for (const row of rows) {
    const key = getKey(row);
    const group = groups.get(key);
    if (group !== undefined) {
      group.push(row);
    } else {
      groups.set(key, [row]);
    }
  }
  return groups;
};

const getAxisValues = (
  rows: RowValues[],
  column: DatasetColumn,
  index: number,
) => {
  const values = [...new Set(rows.map((row) => row[index]))];
  return isDate(column) || isNumeric(column)
    ? values.sort(compareAxisValues)
    : values;
};

type PaddingOpts = {
  rows: RowValues[];
  axisValues: RowValue[];
  axisIndex: number;
  keptIndexes: Set<number>;
};

// A row for an x value the group lacks has no metric values, so the chart
// treats it as it treats a missing value in a breakout series.
const padRows = ({ rows, axisValues, axisIndex, keptIndexes }: PaddingOpts) => {
  const [template] = rows;
  const rowsByAxisValue = groupRows(rows, (row) => row[axisIndex]);
  return axisValues.flatMap(
    (axisValue) =>
      rowsByAxisValue.get(axisValue) ?? [
        template.map((cell, index) => {
          if (index === axisIndex) {
            return axisValue;
          }
          return keptIndexes.has(index) ? cell : null;
        }),
      ],
  );
};

export const getSmallMultiplesNote = (chartCount: number, groupCount: number) =>
  t`Showing the first ${chartCount} of ${groupCount} groups`;

// "Stack series" splits a chart into panels, which a chart of one group
// can't have, and turns stacking off for the whole chart.
export const withoutSplitPanels = (series: SingleSeries): SingleSeries =>
  series.card.visualization_settings["graph.split_panels"] === true
    ? {
        ...series,
        card: {
          ...series.card,
          visualization_settings: {
            ...series.card.visualization_settings,
            "graph.split_panels": false,
          },
        },
      }
    : series;

export const getSmallMultiples = (
  rawSeries: RawSeries,
  settings: ComputedVisualizationSettings,
  maxCharts = MAX_SMALL_MULTIPLES,
): SmallMultiples | null => {
  const columnName = getSmallMultiplesColumn(settings);
  if (columnName === null || rawSeries.length !== 1) {
    return null;
  }
  const [{ card, data }] = rawSeries;
  const indexOf = (name: string | null | undefined) =>
    data.cols.findIndex((column) => column.name === name);
  const groupIndex = indexOf(columnName);
  if (groupIndex < 0 || data.rows.length === 0) {
    return null;
  }

  const dimensions = settings["graph.dimensions"] ?? [];
  const axisIndex = indexOf(dimensions[0]);
  const canPad = axisIndex >= 0 && axisIndex !== groupIndex;
  const axisValues = canPad
    ? getAxisValues(data.rows, data.cols[axisIndex], axisIndex)
    : [];
  // A padded row keeps its group's dimension values, so it joins one of the
  // group's series and adds no series of its own.
  const keptIndexes = new Set([groupIndex, ...dimensions.map(indexOf)]);

  const rowsByGroup = groupRows(data.rows, (row) => row[groupIndex]);
  const column = data.cols[groupIndex];
  const charts = [...rowsByGroup.entries()]
    .slice(0, maxCharts)
    .map(([value, rows]) => ({
      label: formatBreakoutValue(value, column),
      value,
      series: [
        {
          card,
          data: {
            ...data,
            rows: canPad
              ? padRows({ rows, axisValues, axisIndex, keptIndexes })
              : rows,
          },
        },
      ],
    }));

  return { column, charts, groupCount: rowsByGroup.size };
};

const getChartModel = (
  rawSeries: RawSeries,
  settings: ComputedVisualizationSettings,
  renderingContext: RenderingContext,
) => {
  const seriesToRender = extractRemappings(rawSeries);
  const { display } = rawSeries[0].card;
  if (display === "waterfall") {
    return getWaterfallChartModel(
      seriesToRender,
      settings,
      [],
      renderingContext,
    );
  }
  if (display === "scatter") {
    return getScatterPlotModel(seriesToRender, settings, [], renderingContext);
  }
  return getCartesianChartModel(seriesToRender, settings, [], renderingContext);
};

type LegendOpts = {
  rawSeries: RawSeries;
  settings: ComputedVisualizationSettings;
  column: DatasetColumn;
  renderingContext: RenderingContext;
  showAllLegendItems?: boolean;
};

/**
 * The series of the whole result. Empty when the groups are the series, since
 * each chart's label names its one series, and for a chart that isn't cartesian.
 */
export const getSharedLegendItems = ({
  rawSeries,
  settings,
  column,
  renderingContext,
  showAllLegendItems,
}: LegendOpts): LegendItem[] => {
  const [, breakoutDimension] = settings["graph.dimensions"] ?? [];
  if (
    !isCartesianChart(rawSeries[0].card.display) ||
    breakoutDimension === column.name
  ) {
    return [];
  }
  const { seriesModels } = getChartModel(rawSeries, settings, renderingContext);
  return getLegendItems(seriesModels, showAllLegendItems);
};
