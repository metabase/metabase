import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockProductAnalysis } from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import type { HabitSettings } from "./analyses/types";
import {
  buildAnalysisCard,
  getProductAnalysis,
  getSavedRoleColumnKeys,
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

/** The settings a saved analysis stores: all of them but the drill. */
const SETTINGS: Omit<HabitSettings, "drill"> = {
  base_query: ANALYSIS.base_query,
  date_range: "past30days",
  counting: "person",
  granularity: "week",
  "display.settings": { "graph.show_values": true },
  "display.colors": { series: "#EF8C8C" },
  "habit.active": null,
  "habit.values": "percent",
  breakout: null,
};

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const ROLE_COLUMN_KEYS = {
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
};

const DRILL = getHabitDrill(
  getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER),
  6,
);

describe("getProductAnalysis", () => {
  it("gives the kind, the settings and the role columns, without the drill", () => {
    expect(
      getProductAnalysis({
        kind: "habit",
        settings: { ...SETTINGS, drill: DRILL },
        roleColumnKeys: ROLE_COLUMN_KEYS,
      }),
    ).toEqual({ kind: "habit", ...SETTINGS, ...ROLE_COLUMN_KEYS });
  });
});

describe("buildAnalysisCard", () => {
  it("stores the analysis in the card", () => {
    const productAnalysis = {
      kind: "habit" as const,
      ...SETTINGS,
      ...ROLE_COLUMN_KEYS,
    };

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
  it("gives a saved analysis's settings, without its kind and role columns", () => {
    expect(
      getSavedSettings({ kind: "habit", ...SETTINGS, ...ROLE_COLUMN_KEYS }),
    ).toEqual(SETTINGS);
  });
});

describe("getSavedRoleColumnKeys", () => {
  it("gives a saved analysis's role columns", () => {
    expect(
      getSavedRoleColumnKeys({
        kind: "habit",
        ...SETTINGS,
        ...ROLE_COLUMN_KEYS,
      }),
    ).toEqual(ROLE_COLUMN_KEYS);
  });
});
