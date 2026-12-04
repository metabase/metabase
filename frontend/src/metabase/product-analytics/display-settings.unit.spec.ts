import type { VisualizationSettings } from "metabase-types/api";

import {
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
  it("gives nothing when the settings are the derived ones", () => {
    expect(getDisplaySettings({ ...DERIVED }, DERIVED)).toEqual({});
  });

  it("gives the settings the user changed", () => {
    expect(
      getDisplaySettings(
        { ...DERIVED, "graph.show_values": true, "graph.show_goal": false },
        DERIVED,
      ),
    ).toEqual({ "graph.show_values": true, "graph.show_goal": false });
  });

  it("leaves out a change to a setting the analysis derives", () => {
    expect(
      getDisplaySettings(
        {
          ...DERIVED,
          "graph.y_axis.title_text": "Users",
          "graph.show_values": true,
        },
        DERIVED,
      ),
    ).toEqual({ "graph.show_values": true });
  });
});
