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

import {
  EVENTS_PROVIDER,
  ORDERS_EVENT_TABLE,
  getBreakoutClause,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
  getTableQuery,
} from "../test-utils";

import { getClickedDrill, getDrillValues } from "./drill";

registerVisualizations();

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const HABIT_QUERY = getHabitQuery(ORDERS_EVENT_TABLE.id, EVENTS_PROVIDER);

const BROKEN_OUT_HABIT_QUERY = getHabitQuery(
  ORDERS_EVENT_TABLE.id,
  EVENTS_PROVIDER,
  { breakout: getBreakoutClause(TABLE_QUERY, "Product → Category") },
);

describe("getClickedDrill", () => {
  it("drills to the clicked cell's values, naming each column by its key in the query", () => {
    expect(
      getClickedDrill(HABIT_QUERY, {
        column: createMockColumn({ name: "__mb_people" }),
        value: 120,
        dimensions: [
          { column: createMockColumn({ name: "__mb_periods" }), value: 6 },
        ],
      }),
    ).toEqual({
      type: "actors",
      dimensions: [
        { column: getColumnUniqueKey(HABIT_QUERY, "__mb_periods"), value: 6 },
      ],
    });
  });

  it("doesn't drill from a click without a cell's values", () => {
    expect(
      getClickedDrill(HABIT_QUERY, {
        column: createMockColumn({ name: "__mb_people" }),
        value: 120,
      }),
    ).toBeNull();
    expect(getClickedDrill(HABIT_QUERY, { dimensions: [] })).toBeNull();
  });

  it("doesn't drill from a click on a legend item of a broken-out chart", () => {
    expect(
      getClickedDrill(BROKEN_OUT_HABIT_QUERY, {
        dimensions: [
          {
            column: createMockColumn({ name: "__mb_breakout" }),
            value: "Gadget",
          },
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
  name: "__mb_periods",
  base_type: "type/Integer",
});
const BREAKOUT_COLUMN = createMockColumn({
  name: "__mb_breakout",
  base_type: "type/Text",
});
const PEOPLE_COLUMN = createMockColumn({
  name: "__mb_people",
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
        "graph.dimensions": hasBreakout
          ? ["__mb_periods", "__mb_breakout"]
          : ["__mb_periods"],
        "graph.metrics": ["__mb_people"],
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
      __mb_periods: { value: 6, displayValue: "6" },
      __mb_breakout: {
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

    expect(values.get("__mb_breakout")).toEqual({
      value: group,
      displayValue: "(empty)",
    });
  });

  it("formats a value with the chart's column settings", () => {
    const series = getSeries({
      vizSettings: {
        column_settings: {
          [getColumnKey({ name: "__mb_periods" })]: {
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

    expect(values.get("__mb_periods")?.displayValue).toBe("6 days");
  });

  it("leaves out a value whose column the chart doesn't have", () => {
    const values = getDrillValues(
      BROKEN_OUT_HABIT_QUERY,
      getSeries({ hasBreakout: false }),
      getHabitDrill(BROKEN_OUT_HABIT_QUERY, 6, "Gadget"),
    );

    expect([...values.keys()]).toEqual(["__mb_periods"]);
  });
});
