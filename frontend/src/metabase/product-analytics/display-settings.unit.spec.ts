import type { VisualizationSettings } from "metabase-types/api";

import {
  type AnalysisChartSettings,
  applyDisplaySettings,
  getDisplaySettings,
  isDisplayColors,
  isDisplaySettings,
} from "./display-settings";

describe("isDisplaySettings", () => {
  it.each([
    ["an empty map", {}],
    ["a map of chart settings", { "graph.show_values": true }],
  ])("accepts %s", (_description, value) => {
    expect(isDisplaySettings(value)).toBe(true);
  });

  it.each([
    ["nothing", undefined],
    ["null", null],
    ["a string", "graph.show_values"],
    ["a list", [{ "graph.show_values": true }]],
  ])("rejects %s", (_description, value) => {
    expect(isDisplaySettings(value)).toBe(false);
  });
});

describe("isDisplayColors", () => {
  it.each([
    ["an empty map", {}],
    ["a map of colors", { series: "#509EE3", "step.0": "#EF8C8C" }],
  ])("accepts %s", (_description, value) => {
    expect(isDisplayColors(value)).toBe(true);
  });

  it.each([
    ["nothing", undefined],
    ["null", null],
    ["a list", ["#509EE3"]],
    ["a color that isn't a string", { series: 1 }],
    ["a missing color", { series: null }],
  ])("rejects %s", (_description, value) => {
    expect(isDisplayColors(value)).toBe(false);
  });
});

const DERIVED: VisualizationSettings = {
  "graph.dimensions": ["periods"],
  "graph.metrics": ["people"],
  "graph.y_axis.title_text": "People",
};

const DEFAULTS: VisualizationSettings = {
  "small_multiples.column": "breakout",
};

const ANALYSIS_SETTINGS: AnalysisChartSettings = {
  defaultSettings: DEFAULTS,
  derivedSettings: DERIVED,
};

const CHART_SETTINGS: VisualizationSettings = { ...DEFAULTS, ...DERIVED };

describe("applyDisplaySettings", () => {
  it("adds the user's display settings to the analysis's", () => {
    expect(
      applyDisplaySettings(ANALYSIS_SETTINGS, { "graph.show_values": true }),
    ).toEqual({ ...CHART_SETTINGS, "graph.show_values": true });
  });

  it("keeps the settings the analysis derives", () => {
    expect(
      applyDisplaySettings(ANALYSIS_SETTINGS, {
        "graph.show_values": true,
        "graph.metrics": ["periods"],
        "graph.y_axis.title_text": "Users",
      }),
    ).toEqual({ ...CHART_SETTINGS, "graph.show_values": true });
  });

  it("lets the user change a default", () => {
    expect(
      applyDisplaySettings(ANALYSIS_SETTINGS, {
        "small_multiples.column": null,
      }),
    ).toEqual({ ...DERIVED, "small_multiples.column": null });
  });
});

describe("getDisplaySettings", () => {
  it("gives nothing when the settings are the analysis's", () => {
    expect(getDisplaySettings(CHART_SETTINGS, ANALYSIS_SETTINGS)).toEqual({});
  });

  it("gives the settings the user changed", () => {
    expect(
      getDisplaySettings(
        {
          ...CHART_SETTINGS,
          "graph.show_values": true,
          "graph.show_goal": false,
        },
        ANALYSIS_SETTINGS,
      ),
    ).toEqual({ "graph.show_values": true, "graph.show_goal": false });
  });

  it("leaves out a change to a setting the analysis derives", () => {
    expect(
      getDisplaySettings(
        {
          ...CHART_SETTINGS,
          "graph.y_axis.title_text": "Users",
          "graph.show_values": true,
        },
        ANALYSIS_SETTINGS,
      ),
    ).toEqual({ "graph.show_values": true });
  });

  it("gives a default the user changed", () => {
    expect(
      getDisplaySettings(
        { ...CHART_SETTINGS, "small_multiples.column": null },
        ANALYSIS_SETTINGS,
      ),
    ).toEqual({ "small_multiples.column": null });
  });
});
