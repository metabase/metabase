import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCohortsAnalysis,
  createMockProductAnalysis,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import type { HabitSettings } from "./analyses/types";
import {
  buildAnalysisCard,
  getProductAnalysis,
  getSavedSettings,
} from "./analysis-card";
import { getTableQuery } from "./base-query";
import {
  ORDERS_EVENT_TABLE,
  getColumnUniqueKey,
  getHabitDrill,
  getHabitQuery,
} from "./test-utils";

const ANALYSIS = createMockProductAnalysis({ granularity: "week" });

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

/** The settings a saved analysis stores: all of them but the drill. */
const SETTINGS: Omit<HabitSettings, "drill"> = {
  base_query: ANALYSIS.base_query,
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past30days",
  counting: "person",
  granularity: "week",
  "display.settings": { "graph.show_values": true },
  "display.colors": { series: "#EF8C8C" },
  "habit.active": null,
  "habit.values": "percent",
  breakout: null,
};

const DRILL = getHabitDrill(
  getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER),
  6,
);

describe("getProductAnalysis", () => {
  it("gives the kind and the settings, without the drill", () => {
    expect(
      getProductAnalysis({
        kind: "habit",
        settings: { ...SETTINGS, drill: DRILL },
      }),
    ).toEqual({ kind: "habit", ...SETTINGS });
  });

  it("gives a Cohorts analysis its own settings", () => {
    const { kind, ...saved } = createMockCohortsAnalysis({
      "cohorts.return_rule": "or-later",
    });
    const settings = { ...saved, "cohorts.show_empty_periods": true };

    expect(
      getProductAnalysis({ kind, settings: { ...settings, drill: null } }),
    ).toEqual({ kind: "cohorts", ...settings });
  });
});

describe("buildAnalysisCard", () => {
  it("stores the analysis in the card", () => {
    const productAnalysis = { kind: "habit" as const, ...SETTINGS };

    const card = buildAnalysisCard({
      name: "Weekly habit",
      productAnalysis,
      display: "bar",
      vizSettings: { "graph.dimensions": ["periods"] },
    });

    expect(card).toEqual({
      name: "Weekly habit",
      type: "product-analysis",
      display: "bar",
      visualization_settings: { "graph.dimensions": ["periods"] },
      product_analysis: productAnalysis,
    });
  });
});

describe("getSavedSettings", () => {
  it("gives a saved analysis's settings, without its kind", () => {
    expect(getSavedSettings({ kind: "habit", ...SETTINGS })).toEqual(SETTINGS);
  });
});
