import { color } from "metabase/ui/colors";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { RowValue } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../base-query";
import {
  ORDERS_EVENT_TABLE,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
} from "../test-utils";

import { HABIT_CONFIG } from "./habit";
import type { HabitSettings } from "./types";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const SETTINGS: HabitSettings = {
  base_query: Lib.toJsQuery(TABLE_QUERY),
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past90days",
  counting: "person",
  granularity: "day",
  drill: null,
  "display.settings": {},
  "display.colors": {},
  "habit.active": null,
  "habit.values": "count",
};

const PICKED_COLOR = "#EF8C8C";

const PEOPLE_KEY = getColumnKey({ name: "people" });

describe("HABIT_CONFIG.getVizSettings", () => {
  it("shows how many people showed up", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings(SETTINGS);

    expect(vizSettings["graph.y_axis.title_text"]).toBe("People");
    expect(vizSettings.column_settings?.[PEOPLE_KEY]).toBeUndefined();
  });

  it("shows people as a percent of the total", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...SETTINGS,
      "habit.values": "percent",
    });

    expect(vizSettings["graph.y_axis.title_text"]).toBe("Percent of total");
    expect(vizSettings.column_settings?.[PEOPLE_KEY]).toEqual({
      number_style: "percent",
    });
  });

  it("shows people in the shared color, which follows the palette", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings(SETTINGS);

    expect(vizSettings.series_settings?.people).toEqual({
      title: "People",
      color: color("accent0"),
      color_name: "accent0",
    });
  });

  it("shows people in the picked color", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...SETTINGS,
      "display.colors": { series: PICKED_COLOR },
    });

    expect(vizSettings.series_settings?.people).toEqual({
      title: "People",
      color: PICKED_COLOR,
    });
  });
});

describe("HABIT_CONFIG.getColorSlots", () => {
  it("offers the chart's one color, which starts as the shared color", () => {
    expect(HABIT_CONFIG.getColorSlots(SETTINGS)).toEqual([
      { key: "series", label: "Color", color: color("accent0") },
    ]);
  });

  it("gives the picked color", () => {
    expect(
      HABIT_CONFIG.getColorSlots({
        ...SETTINGS,
        "display.colors": { series: PICKED_COLOR },
      }),
    ).toEqual([{ key: "series", label: "Color", color: PICKED_COLOR }]);
  });
});

const HABIT_QUERY = getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER);

const getPeriodsDrill = (value: RowValue) => getHabitDrill(HABIT_QUERY, value);

const TWO_DIMENSION_DRILL: Lib.AnalysisDrill = {
  type: "actors",
  dimensions: [
    ...getPeriodsDrill(6).dimensions,
    { column: getColumnUniqueKey(HABIT_QUERY, "people"), value: 120 },
  ],
};

describe("HABIT_CONFIG.isDrillValid", () => {
  it("accepts a drill to a number of periods", () => {
    expect(HABIT_CONFIG.isDrillValid(getPeriodsDrill(6))).toBe(true);
  });

  it.each([
    ["no number of periods", getPeriodsDrill(null)],
    ["periods that aren't a number", getPeriodsDrill("6")],
    ["more than the number of periods", TWO_DIMENSION_DRILL],
  ])("rejects a drill with %s", (_description, drill) => {
    expect(HABIT_CONFIG.isDrillValid(drill)).toBe(false);
  });
});

describe("HABIT_CONFIG.describeDrill", () => {
  it.each([
    { granularity: "day", periods: 1, label: "People active on 1 day" },
    { granularity: "day", periods: 6, label: "People active on 6 days" },
    { granularity: "week", periods: 1, label: "People active in 1 week" },
    { granularity: "week", periods: 3, label: "People active in 3 weeks" },
  ] as const)(
    "describes people active in $periods periods by $granularity",
    ({ granularity, periods, label }) => {
      expect(
        HABIT_CONFIG.describeDrill(
          { ...SETTINGS, granularity },
          getPeriodsDrill(periods),
        ),
      ).toBe(label);
    },
  );

  it("throws for a drill that isn't valid", () => {
    expect(() =>
      HABIT_CONFIG.describeDrill(SETTINGS, getPeriodsDrill(null)),
    ).toThrow();
    expect(() =>
      HABIT_CONFIG.describeDrill(SETTINGS, TWO_DIMENSION_DRILL),
    ).toThrow();
  });
});
