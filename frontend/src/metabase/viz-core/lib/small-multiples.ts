import { isDate, isNumeric } from "metabase-lib/v1/types/utils/isa";
import type {
  DatasetColumn,
  RawSeries,
  RowValue,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";

import { formatBreakoutValue } from "../echarts/cartesian/model/series";
import type { ComputedVisualizationSettings } from "../types";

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

export const getSmallMultiples = (
  rawSeries: RawSeries,
  settings: ComputedVisualizationSettings,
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
    .slice(0, MAX_SMALL_MULTIPLES)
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
