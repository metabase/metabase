import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockColumn } from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../base-query";
import {
  ORDERS_EVENT_TABLE,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
} from "../test-utils";

import { getClickedDrill, isAnalysisDrill } from "./drill";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const HABIT_QUERY = getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER);
const DRILL = getHabitDrill(HABIT_QUERY, 6);

describe("isAnalysisDrill", () => {
  it.each([
    DRILL,
    {
      type: "actors",
      dimensions: [
        {
          column: getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
          value: "2026-10-05",
        },
        { column: getColumnUniqueKey(TABLE_QUERY, "USER_ID"), value: null },
        { column: getColumnUniqueKey(TABLE_QUERY, "TOTAL"), value: 12.5 },
      ],
    },
  ])("accepts a drill the planner can read", (value) => {
    expect(isAnalysisDrill(value)).toBe(true);
  });

  it.each([
    null,
    "actors",
    { ...DRILL, type: "unknown" },
    { ...DRILL, dimensions: [] },
    { ...DRILL, dimensions: [{ column: null, value: 6 }] },
    { ...DRILL, dimensions: [{ column: "periods", value: 6 }] },
    {
      ...DRILL,
      dimensions: [{ column: ["field", "periods", null], value: 6 }],
    },
    { ...DRILL, dimensions: [{ column: DRILL.dimensions[0].column }] },
  ])("rejects %j", (value) => {
    expect(isAnalysisDrill(value)).toBe(false);
  });
});

describe("getClickedDrill", () => {
  it("drills to the clicked cell's values, naming each column by its key in the query", () => {
    expect(
      getClickedDrill(HABIT_QUERY, {
        column: createMockColumn({ name: "people" }),
        value: 120,
        dimensions: [
          { column: createMockColumn({ name: "periods" }), value: 6 },
        ],
      }),
    ).toEqual({
      type: "actors",
      dimensions: [
        { column: getColumnUniqueKey(HABIT_QUERY, "periods"), value: 6 },
      ],
    });
  });

  it("doesn't drill from a click without a cell's values", () => {
    expect(
      getClickedDrill(HABIT_QUERY, {
        column: createMockColumn({ name: "people" }),
        value: 120,
      }),
    ).toBeNull();
    expect(getClickedDrill(HABIT_QUERY, { dimensions: [] })).toBeNull();
  });

  it("doesn't drill from a click on a column the query doesn't return", () => {
    expect(
      getClickedDrill(HABIT_QUERY, {
        dimensions: [
          { column: createMockColumn({ name: "browser" }), value: "Firefox" },
        ],
      }),
    ).toBeNull();
  });
});
