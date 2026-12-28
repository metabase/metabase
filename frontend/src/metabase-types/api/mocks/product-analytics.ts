import type {
  DatasetData,
  JsProductAnalysis,
  RowValues,
} from "metabase-types/api";

import { createMockColumn, createMockDatasetData } from "./dataset";
import { EMPTY_STRUCTURED_QUERY } from "./query";

/**
 * A stand-in for a saved analysis, for tests that don't read it. Tests that do
 * build one with `LibAnalysis`.
 */
export const createMockProductAnalysis = (
  opts: Record<string, unknown> = {},
): JsProductAnalysis => {
  const analysis: unknown = {
    kind: "habit",
    base_query: EMPTY_STRUCTURED_QUERY,
    date_range: "past90days",
    granularity: "day",
    ...opts,
  };
  // `JsProductAnalysis` is opaque, and only Lib makes a real one.
  return analysis as JsProductAnalysis;
};

/** A Habit analysis's result: how many people were active in each number of periods. */
export const createMockHabitDatasetData = (
  rows: RowValues[] = [
    [1, 10],
    [2, 5],
  ],
): DatasetData =>
  createMockDatasetData({
    cols: [
      createMockColumn({ name: "__mb_periods", base_type: "type/Integer" }),
      createMockColumn({ name: "__mb_people", base_type: "type/Integer" }),
    ],
    rows,
  });
