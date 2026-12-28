import type { VisualizationSettings } from "metabase-types/api";

import {
  type AnalysisChartSettings,
  applyDisplaySettings,
  getDisplaySettings,
} from "./display-settings";

const DERIVED: VisualizationSettings = {
  "graph.dimensions": ["__mb_periods"],
  "graph.metrics": ["__mb_people"],
  "graph.y_axis.title_text": "People",
};

const DEFAULTS: VisualizationSettings = {
  "small_multiples.column": "__mb_breakout",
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
        "graph.metrics": ["__mb_periods"],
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
