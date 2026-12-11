import type { DatePickerValue } from "metabase/querying/common/types";
import { serializeDateParameterValue } from "metabase/querying/parameters/utils/parsing";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../base-query";
import {
  getQueryEventDefinition,
  toJsEventDefinition,
} from "../event-definition";
import {
  ORDERS_EVENT_TABLE,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
  getJsBreakout,
} from "../test-utils";

import { computeAnalysisSettings } from "./config";
import type { AnalysisContext } from "./types";

const CONTEXT: AnalysisContext = {
  table: ORDERS_EVENT_TABLE,
  metadataProvider: SAMPLE_PROVIDER,
};

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const FILTERED_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      filters: [
        {
          type: "operator",
          operator: ">",
          args: [
            { type: "column", name: "TOTAL" },
            { type: "literal", value: 100 },
          ],
        },
      ],
    },
  ],
});

const EVENT = toJsEventDefinition(
  getQueryEventDefinition(FILTERED_QUERY, "Big orders"),
);

const HABIT_DEFAULTS = {
  base_query: Lib.toJsQuery(TABLE_QUERY),
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past90days",
  counting: "person",
  granularity: "day",
  "display.settings": {},
  "display.colors": {},
  drill: null,
  "habit.active": null,
  "habit.values": "count",
  breakout: null,
};

const BREAKOUT = getJsBreakout(TABLE_QUERY, "Product → Category");

const DRILL = getHabitDrill(
  getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER),
  6,
);

describe("computeAnalysisSettings", () => {
  it("gives every setting a default when nothing is stored", () => {
    expect(computeAnalysisSettings("habit", CONTEXT, {})).toEqual(
      HABIT_DEFAULTS,
    );
  });

  it("keeps stored values that are valid for the kind", () => {
    expect(
      computeAnalysisSettings("habit", CONTEXT, {
        base_query: Lib.toJsQuery(FILTERED_QUERY),
        "columns.person": getColumnUniqueKey(TABLE_QUERY, "PRODUCT_ID"),
        "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
        date_range: "2026-01-01~2026-03-31",
        counting: "person",
        granularity: "week",
        "display.settings": { "graph.show_values": true },
        "display.colors": { series: "#EF8C8C" },
        drill: DRILL,
        "habit.active": EVENT,
        "habit.values": "percent",
        breakout: BREAKOUT,
      }),
    ).toEqual({
      base_query: Lib.toJsQuery(FILTERED_QUERY),
      "columns.person": getColumnUniqueKey(TABLE_QUERY, "PRODUCT_ID"),
      "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
      date_range: "2026-01-01~2026-03-31",
      counting: "person",
      granularity: "week",
      "display.settings": { "graph.show_values": true },
      "display.colors": { series: "#EF8C8C" },
      drill: DRILL,
      "habit.active": EVENT,
      "habit.values": "percent",
      breakout: BREAKOUT,
    });
  });

  it.each<[string, DatePickerValue]>([
    ["past days", { type: "relative", value: -30, unit: "day" }],
    ["the current month", { type: "relative", value: 0, unit: "month" }],
    ["next weeks", { type: "relative", value: 2, unit: "week" }],
    [
      "past days, starting earlier",
      {
        type: "relative",
        value: -30,
        unit: "day",
        offsetValue: -1,
        offsetUnit: "month",
      },
    ],
    [
      "a day",
      {
        type: "specific",
        operator: "=",
        values: [new Date(2026, 0, 1)],
        hasTime: false,
      },
    ],
    [
      "before a date",
      {
        type: "specific",
        operator: "<",
        values: [new Date(2026, 0, 1)],
        hasTime: false,
      },
    ],
    [
      "after a date",
      {
        type: "specific",
        operator: ">",
        values: [new Date(2026, 0, 1)],
        hasTime: false,
      },
    ],
    [
      "between dates",
      {
        type: "specific",
        operator: "between",
        values: [new Date(2026, 0, 1), new Date(2026, 2, 31)],
        hasTime: false,
      },
    ],
    [
      "excluded days of the week",
      { type: "exclude", operator: "!=", unit: "day-of-week", values: [1, 7] },
    ],
  ])("keeps a date range from the date picker: %s", (_description, value) => {
    const dateRange = serializeDateParameterValue(value);
    expect(
      computeAnalysisSettings("habit", CONTEXT, { date_range: dateRange }),
    ).toEqual({ ...HABIT_DEFAULTS, date_range: dateRange });
  });

  it.each([
    ["a counting option the kind doesn't offer", { counting: "session" }],
    ["an unknown counting option", { counting: "company" }],
    ["a granularity the kind doesn't offer", { granularity: "month" }],
    ["a date range that can't be parsed", { date_range: "not a date" }],
    ["a month, which the date picker can't produce", { date_range: "2026-03" }],
    [
      "a quarter, which the date picker can't produce",
      { date_range: "Q1-2026" },
    ],
    ["a date range that isn't a string", { date_range: 90 }],
    ["a base query that isn't an object", { base_query: "query" }],
    ["a person column that's a name", { "columns.person": "USER_ID" }],
    ["a timestamp column that isn't a string", { "columns.timestamp": 1 }],
    [
      "a base query with more than one stage",
      { base_query: Lib.toJsQuery(Lib.appendStage(FILTERED_QUERY)) },
    ],
    [
      "an active event without conditions",
      { "habit.active": { ...EVENT, conditions: [] } },
    ],
    ["an active event that isn't an object", { "habit.active": "signup" }],
    ["values Habit doesn't offer", { "habit.values": "ratio" }],
    ["a breakout that's a column name", { breakout: "CATEGORY" }],
    ["a breakout that's a filter", { breakout: EVENT.conditions[0] }],
    ["display settings that aren't a map", { "display.settings": "bar" }],
    ["display settings in a list", { "display.settings": [] }],
    ["display colors that aren't a map", { "display.colors": "#EF8C8C" }],
    [
      "a display color that isn't a string",
      { "display.colors": { series: 1 } },
    ],
    ["a drill without dimensions", { drill: { ...DRILL, dimensions: [] } }],
    ["a drill of an unknown type", { drill: { ...DRILL, type: "segment" } }],
  ])("falls back to the default for %s", (_description, stored) => {
    expect(computeAnalysisSettings("habit", CONTEXT, stored)).toEqual(
      HABIT_DEFAULTS,
    );
  });

  it("throws when the table has no column for a role", () => {
    const context = {
      ...CONTEXT,
      table: {
        ...ORDERS_EVENT_TABLE,
        event_settings: {
          ...ORDERS_EVENT_TABLE.event_settings,
          "columns.person": "NOT_A_COLUMN",
        },
      },
    };

    expect(() => computeAnalysisSettings("habit", context, {})).toThrow();
  });

  it("drops stored keys the kind doesn't have", () => {
    expect(
      computeAnalysisSettings("habit", CONTEXT, {
        "funnel.window": { value: 1, unit: "day" },
      }),
    ).toEqual(HABIT_DEFAULTS);
  });
  describe("cohorts", () => {
    const {
      "habit.active": _active,
      "habit.values": _values,
      ...common
    } = HABIT_DEFAULTS;
    const COHORTS_DEFAULTS = {
      ...common,
      granularity: "week",
      "cohorts.start": null,
      "cohorts.return": null,
      "cohorts.return_rule": "exactly",
    };

    it("gives every setting a default when nothing is stored", () => {
      expect(computeAnalysisSettings("cohorts", CONTEXT, {})).toEqual(
        COHORTS_DEFAULTS,
      );
    });

    it("keeps stored values that are valid for the kind", () => {
      const stored = {
        granularity: "month",
        "display.settings": { "cohort.value_format": "counts" },
        "cohorts.start": EVENT,
        "cohorts.return": EVENT,
        "cohorts.return_rule": "or-later",
      };

      expect(computeAnalysisSettings("cohorts", CONTEXT, stored)).toEqual({
        ...COHORTS_DEFAULTS,
        ...stored,
      });
    });

    it("uses the default in place of a stored value the kind doesn't allow", () => {
      expect(
        computeAnalysisSettings("cohorts", CONTEXT, {
          granularity: "year",
          "cohorts.start": { name: null, conditions: [] },
          "cohorts.return": "any",
          "cohorts.return_rule": "sometimes",
        }),
      ).toEqual(COHORTS_DEFAULTS);
    });

    it("drops a stored breakout, which Cohorts doesn't have", () => {
      expect(
        computeAnalysisSettings("cohorts", CONTEXT, { breakout: BREAKOUT })
          .breakout,
      ).toBeNull();
    });

    it("drops another kind's settings", () => {
      expect(
        computeAnalysisSettings("cohorts", CONTEXT, {
          "habit.values": "percent",
        }),
      ).toEqual(COHORTS_DEFAULTS);
    });
  });

  it("doesn't let Habit run by month, which only Cohorts offers", () => {
    expect(
      computeAnalysisSettings("habit", CONTEXT, { granularity: "month" })
        .granularity,
    ).toBe("day");
  });
});
