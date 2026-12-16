import * as Lib from "metabase-lib";
import type { RowValue } from "metabase-types/api";

import { getStatsBaseQuery } from "../../stats/utils";

export type NumberRange = {
  min: number;
  max: number;
  step: number;
};

export type Histogram = NumberRange & {
  counts: number[];
};

export const HISTOGRAM_BIN_COUNT = 80;
const BIN_EXPRESSION_NAME = "stats_bin";

export const getRangeQuery = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
): Lib.Query => {
  const baseQuery = getStatsBaseQuery(query, stageIndex);
  const minQuery = Lib.aggregate(
    baseQuery,
    stageIndex,
    Lib.expressionClause("min", [column]),
  );
  return Lib.aggregate(
    minQuery,
    stageIndex,
    Lib.expressionClause("max", [column]),
  );
};

export const roundToStep = (
  value: number,
  step: number,
  round: (value: number) => number = Math.round,
) => {
  const decimals = Math.max(0, -Math.floor(Math.log10(step)));
  return Number((round(value / step) * step).toFixed(decimals));
};

const getStep = (min: number, max: number, isInteger: boolean) => {
  const step = 10 ** Math.floor(Math.log10((max - min) / 1000));
  return isInteger ? Math.max(step, 1) : step;
};

export const parseRange = (
  rows: RowValue[][],
  isInteger: boolean,
): NumberRange | null => {
  const [min, max] = rows[0] ?? [];
  if (typeof min !== "number" || typeof max !== "number" || min >= max) {
    return null;
  }
  const step = getStep(min, max, isInteger);
  return {
    min: roundToStep(min, step, Math.floor),
    max: roundToStep(max, step, Math.ceil),
    step,
  };
};

export const getHistogramQuery = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
  { min, max }: NumberRange,
): Lib.Query | null => {
  const baseQuery = getStatsBaseQuery(query, stageIndex);
  const binClause = Lib.expressionClause("floor", [
    Lib.expressionClause("/", [
      Lib.expressionClause("*", [
        Lib.expressionClause("-", [column, min]),
        HISTOGRAM_BIN_COUNT,
      ]),
      max - min,
    ]),
  ]);
  const binQuery = Lib.expression(
    baseQuery,
    stageIndex,
    BIN_EXPRESSION_NAME,
    binClause,
  );
  const binColumn = Lib.breakoutableColumns(binQuery, stageIndex).find(
    (column) =>
      Lib.displayInfo(binQuery, stageIndex, column).name ===
      BIN_EXPRESSION_NAME,
  );
  return binColumn
    ? Lib.aggregateByCount(
        Lib.breakout(binQuery, stageIndex, binColumn),
        stageIndex,
      )
    : null;
};

export const parseHistogramCounts = (rows: RowValue[][]): number[] =>
  rows.reduce<number[]>((counts, [bin, count]) => {
    if (typeof bin !== "number" || typeof count !== "number") {
      return counts;
    }
    const binIndex = Math.min(Math.max(bin, 0), HISTOGRAM_BIN_COUNT - 1);
    return counts.map((binCount, index) =>
      index === binIndex ? binCount + count : binCount,
    );
  }, new Array<number>(HISTOGRAM_BIN_COUNT).fill(0));
