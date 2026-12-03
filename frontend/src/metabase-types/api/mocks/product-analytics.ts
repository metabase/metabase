import type { ColumnUniqueKey, ProductAnalysis } from "metabase-types/api";

import { EMPTY_STRUCTURED_QUERY } from "./query";

// Only Lib makes a real key, from a query this mock doesn't have. Tests that
// resolve the role columns pass keys from `Lib.columnUniqueKey`.
const MOCK_PERSON_KEY = "person" as ColumnUniqueKey;
// Same as above: a stand-in key, since there's no query to make one from.
const MOCK_TIMESTAMP_KEY = "timestamp" as ColumnUniqueKey;

export const createMockProductAnalysis = (
  opts?: Partial<ProductAnalysis>,
): ProductAnalysis => ({
  kind: "habit",
  base_query: EMPTY_STRUCTURED_QUERY,
  date_range: "past90days",
  counting: "person",
  granularity: "day",
  "columns.person": MOCK_PERSON_KEY,
  "columns.timestamp": MOCK_TIMESTAMP_KEY,
  "habit.active": null,
  "habit.values": "count",
  breakout: null,
  ...opts,
});
