import type {
  CohortsAnalysis,
  ColumnUniqueKey,
  DatasetData,
  HabitAnalysis,
  RowValues,
} from "metabase-types/api";

import { createMockColumn, createMockDatasetData } from "./dataset";
import { EMPTY_STRUCTURED_QUERY } from "./query";

// Only Lib makes a real key, from a query this mock doesn't have. Tests that
// resolve the role columns pass keys from `Lib.columnUniqueKey`.
const MOCK_PERSON_KEY = "person" as ColumnUniqueKey;
// Same as above: a stand-in key, since there's no query to make one from.
const MOCK_TIMESTAMP_KEY = "timestamp" as ColumnUniqueKey;

export const createMockProductAnalysis = (
  opts?: Partial<HabitAnalysis>,
): HabitAnalysis => ({
  kind: "habit",
  base_query: EMPTY_STRUCTURED_QUERY,
  date_range: "past90days",
  counting: "person",
  granularity: "day",
  "columns.person": MOCK_PERSON_KEY,
  "columns.timestamp": MOCK_TIMESTAMP_KEY,
  "display.settings": {},
  "display.colors": {},
  "habit.active": null,
  "habit.values": "count",
  breakout: null,
  ...opts,
});

export const createMockCohortsAnalysis = (
  opts?: Partial<CohortsAnalysis>,
): CohortsAnalysis => ({
  kind: "cohorts",
  base_query: EMPTY_STRUCTURED_QUERY,
  date_range: "past90days",
  counting: "person",
  granularity: "week",
  "columns.person": MOCK_PERSON_KEY,
  "columns.timestamp": MOCK_TIMESTAMP_KEY,
  "display.settings": {},
  "display.colors": {},
  "cohorts.start": null,
  "cohorts.return": null,
  "cohorts.return_rule": "exactly",
  "cohorts.show_empty_periods": false,
  breakout: null,
  ...opts,
});

/** A Habit analysis's result: how many people were active in each number of periods. */
export const createMockHabitDatasetData = (
  rows: RowValues[] = [
    [1, 10],
    [2, 5],
  ],
): DatasetData =>
  createMockDatasetData({
    cols: [
      createMockColumn({ name: "periods", base_type: "type/Integer" }),
      createMockColumn({ name: "people", base_type: "type/Integer" }),
    ],
    rows,
  });
