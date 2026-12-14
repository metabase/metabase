import type { VisualizationSettings } from "metabase-types/api";

import { applyDisplaySettings, getDisplaySettings } from "./display-settings";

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
