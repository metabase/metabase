import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { CohortsAnalysis, HabitAnalysis } from "metabase-types/api";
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

const SAVED_SETTINGS: Omit<HabitAnalysis, "kind"> = {
  base_query: ANALYSIS.base_query,
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past30days",
  granularity: "week",
  "display.settings": { "graph.show_values": true },
  "display.colors": { series: "#EF8C8C" },
  "habit.active": null,
  "habit.values": "percent",
  breakout: null,
};

const SETTINGS: HabitSettings = {
  ...SAVED_SETTINGS,
  counting: "person",
  drill: null,
};

const DRILL = getHabitDrill(
  getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER),
  6,
);

describe("getProductAnalysis", () => {
  it("gives the kind and the settings a save keeps, without the counting and the drill", () => {
    expect(
      getProductAnalysis({
        kind: "habit",
        settings: { ...SETTINGS, drill: DRILL },
      }),
    ).toEqual({ kind: "habit", ...SAVED_SETTINGS });
  });

  it("gives a Cohorts analysis its own settings, without a breakout", () => {
    const { kind, ...mockSettings } = createMockCohortsAnalysis({
      "cohorts.return_rule": "or-later",
    });
    const savedSettings = {
      ...mockSettings,
      "cohorts.show_empty_periods": true,
    };

    // Typed as the kind's own analysis, not as any kind's.
    const analysis: CohortsAnalysis = getProductAnalysis({
      kind,
      settings: {
        ...savedSettings,
        counting: "person",
        breakout: null,
        drill: null,
      },
    });

    expect(analysis).toEqual({ kind: "cohorts", ...savedSettings });
  });

  it("leaves out anything else the settings hold", () => {
    const analysis = getProductAnalysis({
      kind: "habit",
      settings: { ...SETTINGS, ...{ "cohorts.start": null } },
    });

    expect(analysis).toEqual({ kind: "habit", ...SAVED_SETTINGS });
  });
});

describe("buildAnalysisCard", () => {
  it("stores the analysis in the card", () => {
    const productAnalysis = { kind: "habit" as const, ...SAVED_SETTINGS };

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
    expect(getSavedSettings({ kind: "habit", ...SAVED_SETTINGS })).toEqual(
      SAVED_SETTINGS,
    );
  });
});
