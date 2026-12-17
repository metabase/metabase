import { registerVisualizations } from "metabase/visualizations/register";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../base-query";
import {
  ORDERS_EVENT_TABLE,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
  getJsBreakout,
} from "../test-utils";

import { getClickedDrill, getDrillValues, isAnalysisDrill } from "./drill";

registerVisualizations();

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const HABIT_QUERY = getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER);
const DRILL = getHabitDrill(HABIT_QUERY, 6);

const BROKEN_OUT_HABIT_QUERY = getHabitQuery(
  ORDERS_EVENT_TABLE,
  SAMPLE_PROVIDER,
  getJsBreakout(TABLE_QUERY, "Product → Category"),
);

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

  it("doesn't drill from a click on a legend item of a broken-out chart", () => {
    expect(
      getClickedDrill(BROKEN_OUT_HABIT_QUERY, {
        dimensions: [
          { column: createMockColumn({ name: "breakout" }), value: "Gadget" },
        ],
      }),
    ).toBeNull();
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

const PERIODS_COLUMN = createMockColumn({
  name: "periods",
  base_type: "type/Integer",
});
const BREAKOUT_COLUMN = createMockColumn({
  name: "breakout",
  base_type: "type/Text",
});
const PEOPLE_COLUMN = createMockColumn({
  name: "people",
  base_type: "type/Integer",
});

type SeriesOpts = {
  hasBreakout?: boolean;
  vizSettings?: VisualizationSettings;
};

const getSeries = ({
  hasBreakout = true,
  vizSettings = {},
}: SeriesOpts = {}): RawSeries => [
  {
    card: createMockCard({
      display: "bar",
      visualization_settings: {
        "graph.dimensions": hasBreakout ? ["periods", "breakout"] : ["periods"],
        "graph.metrics": ["people"],
        ...vizSettings,
      },
    }),
    data: createMockDatasetData({
      cols: hasBreakout
        ? [PERIODS_COLUMN, BREAKOUT_COLUMN, PEOPLE_COLUMN]
        : [PERIODS_COLUMN, PEOPLE_COLUMN],
      rows: [],
    }),
  },
];

describe("getDrillValues", () => {
  it("gives each clicked value by its column's name, whatever the order", () => {
    const drill = getHabitDrill(BROKEN_OUT_HABIT_QUERY, 6, "Gadget");
    const reversedDrill = {
      ...drill,
      dimensions: [...drill.dimensions].reverse(),
    };

    const values = getDrillValues(
      BROKEN_OUT_HABIT_QUERY,
      getSeries(),
      reversedDrill,
    );

    expect(Object.fromEntries(values)).toEqual({
      periods: { value: 6, displayValue: "6" },
      breakout: {
        value: "Gadget",
        displayValue: "Gadget",
      },
    });
  });

  it.each([null, ""])("shows %j as (empty)", (group) => {
    const values = getDrillValues(
      BROKEN_OUT_HABIT_QUERY,
      getSeries(),
      getHabitDrill(BROKEN_OUT_HABIT_QUERY, 6, group),
    );

    expect(values.get("breakout")).toEqual({
      value: group,
      displayValue: "(empty)",
    });
  });

  it("formats a value with the chart's column settings", () => {
    const series = getSeries({
      vizSettings: {
        column_settings: {
          [getColumnKey({ name: "periods" })]: {
            suffix: " days",
          },
        },
      },
    });

    const values = getDrillValues(
      BROKEN_OUT_HABIT_QUERY,
      series,
      getHabitDrill(BROKEN_OUT_HABIT_QUERY, 6, "Gadget"),
    );

    expect(values.get("periods")?.displayValue).toBe("6 days");
  });

  it("leaves out a value whose column the chart doesn't have", () => {
    const values = getDrillValues(
      BROKEN_OUT_HABIT_QUERY,
      getSeries({ hasBreakout: false }),
      getHabitDrill(BROKEN_OUT_HABIT_QUERY, 6, "Gadget"),
    );

    expect([...values.keys()]).toEqual(["periods"]);
  });
});
