import { registerVisualizations } from "metabase/visualizations/register";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockHabitDatasetData,
} from "metabase-types/api/mocks";

import {
  applyDisplaySettings,
  getDisplaySettings,
  isDisplayColors,
  isDisplaySettings,
} from "./display-settings";

registerVisualizations();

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

describe("applyDisplaySettings", () => {
  it("adds the user's display settings to the derived ones", () => {
    expect(
      applyDisplaySettings(DERIVED, { "graph.show_values": true }),
    ).toEqual({ ...DERIVED, "graph.show_values": true });
  });

  it("keeps the settings the analysis derives", () => {
    expect(
      applyDisplaySettings(DERIVED, {
        "graph.show_values": true,
        "graph.metrics": ["periods"],
        "graph.y_axis.title_text": "Users",
      }),
    ).toEqual({ ...DERIVED, "graph.show_values": true });
  });
});

describe("getDisplaySettings", () => {
  const SERIES: RawSeries = [
    {
      card: createMockCard({ display: "bar", visualization_settings: DERIVED }),
      data: createMockHabitDatasetData(),
    },
  ];

  it("gives nothing when the settings are the derived ones", () => {
    expect(getDisplaySettings(SERIES, { ...DERIVED }, DERIVED)).toEqual({});
  });

  it("gives a setting the user changed", () => {
    expect(
      getDisplaySettings(
        SERIES,
        { ...DERIVED, "graph.show_values": true },
        DERIVED,
      ),
    ).toEqual({ "graph.show_values": true });
  });

  it("leaves out a change to a setting the analysis derives", () => {
    expect(
      getDisplaySettings(
        SERIES,
        {
          ...DERIVED,
          "graph.y_axis.title_text": "Users",
          "graph.show_values": true,
        },
        DERIVED,
      ),
    ).toEqual({ "graph.show_values": true });
  });

  it.each<[string, VisualizationSettings]>([
    ["an option turned back off", { "graph.show_values": false }],
    ["a goal line turned back off", { "graph.show_goal": false }],
    ["a goal set back to the chart's own value", { "graph.goal_value": 0 }],
  ])("leaves out a change that's undone: %s", (_description, undone) => {
    expect(
      getDisplaySettings(SERIES, { ...DERIVED, ...undone }, DERIVED),
    ).toEqual({});
  });

  it("keeps the other changes when one is undone", () => {
    expect(
      getDisplaySettings(
        SERIES,
        {
          ...DERIVED,
          "graph.show_goal": true,
          "graph.goal_value": 5,
          "graph.show_values": false,
        },
        DERIVED,
      ),
    ).toEqual({ "graph.show_goal": true, "graph.goal_value": 5 });
  });
});
