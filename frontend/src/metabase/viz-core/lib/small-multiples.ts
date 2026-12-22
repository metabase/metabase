import { t } from "ttag";
import _ from "underscore";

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
import type { ComputedVisualizationSettings } from "../types";
import type { RenderingContext } from "../types/rendering";

import { extractRemappings } from "./remapping";
import {
  getSmallMultiplesColumn,
  hasOneSeriesPerSmallMultiple,
} from "./settings/small-multiples";

export const MAX_SMALL_MULTIPLES = 20;

const SMALL_MULTIPLES_DISPLAYS: ReadonlySet<string> = new Set([
  "line",
  "area",
  "bar",
  "combo",
]);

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

// An ad-hoc card opened from a URL can come without settings.
type MaybeWithoutSettings = Pick<SingleSeries["card"], "display"> & {
  visualization_settings?: VisualizationSettings;
};

export const isSmallMultiplesCard = (card: MaybeWithoutSettings): boolean =>
  SMALL_MULTIPLES_DISPLAYS.has(card.display) &&
  getSmallMultiplesColumn(card.visualization_settings) !== null;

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

// With content translation on, `row` holds what the chart shows and
// `stableRow` the values of the query, which the chart keys its series by.
type Entry = { row: RowValues; stableRow: RowValues };

const groupEntries = (
  entries: Entry[],
  index: number,
): Map<RowValue, Entry[]> => {
  const groups = new Map<RowValue, Entry[]>();
  for (const entry of entries) {
    const key = entry.stableRow[index];
    const group = groups.get(key);
    if (group !== undefined) {
      group.push(entry);
    } else {
      groups.set(key, [entry]);
    }
  }
  return groups;
};

const getAxisValues = (
  entriesByAxisValue: Map<RowValue, Entry[]>,
  column: DatasetColumn,
) => {
  const values = [...entriesByAxisValue.keys()];
  return isDate(column) || isNumeric(column)
    ? values.sort(compareAxisValues)
    : values;
};

type PaddingOpts = {
  entries: Entry[];
  entriesByAxisValue: Map<RowValue, Entry[]>;
  axisValues: RowValue[];
  axisIndex: number;
  axisIndexes: Set<number>;
  keptIndexes: Set<number>;
};

// A row for an x value the group lacks has no metric values, so the chart
// treats it as it treats a missing value in a breakout series. It takes the
// x value, and the name it is shown by, from a row of another group.
const padEntries = ({
  entries,
  entriesByAxisValue,
  axisValues,
  axisIndex,
  axisIndexes,
  keptIndexes,
}: PaddingOpts): Entry[] => {
  const [template] = entries;
  const groupEntriesByAxisValue = groupEntries(entries, axisIndex);
  const pad = (templateRow: RowValues, axisRow: RowValues) =>
    templateRow.map((cell, index) => {
      if (axisIndexes.has(index)) {
        return axisRow[index];
      }
      return keptIndexes.has(index) ? cell : null;
    });

  return axisValues.flatMap((axisValue) => {
    const [axisEntry] = entriesByAxisValue.get(axisValue) ?? [];
    return (
      groupEntriesByAxisValue.get(axisValue) ?? [
        {
          row: pad(template.row, axisEntry.row),
          stableRow: pad(template.stableRow, axisEntry.stableRow),
        },
      ]
    );
  });
};

export const getSmallMultiplesNote = (chartCount: number, groupCount: number) =>
  t`Showing the first ${chartCount} of ${groupCount} charts`;

export const getSmallMultiples = (
  rawSeries: RawSeries,
  settings: ComputedVisualizationSettings,
): SmallMultiples | null => {
  const columnName = getSmallMultiplesColumn(settings);
  if (columnName === null || rawSeries.length !== 1) {
    return null;
  }
  const [{ card, data }] = rawSeries;
  const { cols, rows, untranslatedRows } = data;
  const indexOf = (name: string | null | undefined) =>
    cols.findIndex((column) => column.name === name);
  const groupIndex = indexOf(columnName);
  const isMetric = settings["graph.metrics"]?.includes(columnName) === true;
  if (
    !SMALL_MULTIPLES_DISPLAYS.has(card.display) ||
    groupIndex < 0 ||
    isMetric ||
    rows.length === 0
  ) {
    return null;
  }

  // A column of display names travels with the column it names.
  const withDisplayColumns = (indexes: number[]) =>
    new Set(
      cols.flatMap((column, index) =>
        indexes.includes(index) ||
        (column.remapped_from != null &&
          indexes.includes(indexOf(column.remapped_from)))
          ? [index]
          : [],
      ),
    );
  const dimensions = settings["graph.dimensions"] ?? [];
  const axisIndex = indexOf(dimensions[0]);
  const canPad = axisIndex >= 0 && axisIndex !== groupIndex;
  const axisIndexes = withDisplayColumns([axisIndex]);
  // A padded row keeps its group's dimension values, so it joins one of the
  // group's series and adds no series of its own.
  const keptIndexes = withDisplayColumns([
    groupIndex,
    ...dimensions.map(indexOf),
  ]);

  const entries = rows.map((row, index) => ({
    row,
    stableRow: untranslatedRows?.[index] ?? row,
  }));
  const entriesByAxisValue = canPad
    ? groupEntries(entries, axisIndex)
    : new Map<RowValue, Entry[]>();
  const axisValues = canPad
    ? getAxisValues(entriesByAxisValue, cols[axisIndex])
    : [];

  const column = cols[groupIndex];
  const seriesGroupSettings = getSeriesGroupSettings(settings);
  const groups = _.sortBy(
    [...groupEntries(entries, groupIndex)]
      .map(([value, groupedEntries]) => ({
        value,
        groupedEntries,
        seriesSettings: seriesGroupSettings.get(
          formatBreakoutValue(value, column),
        ),
      }))
      .filter(({ seriesSettings }) => seriesSettings?.isShown !== false),
    ({ seriesSettings }) => seriesSettings?.index ?? Infinity,
  );
  const labelIndex = cols.findIndex(
    (displayColumn) => displayColumn.remapped_from === column.name,
  );
  const charts = groups
    .slice(0, MAX_SMALL_MULTIPLES)
    .map(({ value, groupedEntries, seriesSettings }) => {
      const [{ row }] = groupedEntries;
      const chartEntries = canPad
        ? padEntries({
            entries: groupedEntries,
            entriesByAxisValue,
            axisValues,
            axisIndex,
            axisIndexes,
            keptIndexes,
          })
        : groupedEntries;
      return {
        label:
          seriesSettings?.title ??
          (labelIndex >= 0
            ? formatBreakoutValue(row[labelIndex], cols[labelIndex])
            : formatBreakoutValue(row[groupIndex], column)),
        value,
        series: [
          {
            card,
            data: {
              ...data,
              rows: chartEntries.map((entry) => entry.row),
              ...(untranslatedRows && {
                untranslatedRows: chartEntries.map((entry) => entry.stableRow),
              }),
            },
          },
        ],
      };
    });

  return { column, charts, groupCount: groups.length };
};

type SeriesGroupSettings = {
  /** The group's place among the chart's series. */
  index: number;
  isShown: boolean;
  title: string | undefined;
};

/**
 * How the chart shows each group when the groups are its series, by the
 * series's key. Empty when they're the values of any other column.
 */
const getSeriesGroupSettings = (
  settings: ComputedVisualizationSettings,
): Map<string, SeriesGroupSettings> => {
  const seriesOrder = hasOneSeriesPerSmallMultiple(settings)
    ? (settings["graph.series_order"] ?? [])
    : [];
  return new Map(
    seriesOrder.map(({ key, enabled }, index) => [
      key,
      {
        index,
        isShown: enabled,
        title: settings.series_settings?.[key]?.title,
      },
    ]),
  );
};

type LegendOpts = {
  rawSeries: RawSeries;
  settings: ComputedVisualizationSettings;
  renderingContext: RenderingContext;
  showAllLegendItems?: boolean;
};

/**
 * The series of the whole result. Empty when the groups are the series, since
 * each chart's label names its one series.
 */
export const getSharedLegendItems = ({
  rawSeries,
  settings,
  renderingContext,
  showAllLegendItems,
}: LegendOpts): LegendItem[] => {
  if (hasOneSeriesPerSmallMultiple(settings)) {
    return [];
  }
  const { seriesModels } = getCartesianChartModel(
    extractRemappings(rawSeries),
    settings,
    [],
    renderingContext,
  );
  return getLegendItems(seriesModels, showAllLegendItems);
};
