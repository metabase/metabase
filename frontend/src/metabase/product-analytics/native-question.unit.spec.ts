import type { VisualizationSettings } from "metabase-types/api";

import { getNativeQuestionVizSettings } from "./native-question";

describe("getNativeQuestionVizSettings", () => {
  it("turns on the question's own Stack series in place of small multiples", () => {
    expect(
      getNativeQuestionVizSettings({
        "graph.dimensions": ["periods", "breakout"],
        "small_multiples.column": "breakout",
      }),
    ).toEqual({
      "graph.dimensions": ["periods", "breakout"],
      "graph.split_panels": true,
    });
  });

  it("doesn't split the chart by series when the small multiples are of another column", () => {
    const vizSettings: VisualizationSettings = {
      "graph.dimensions": ["period", "state"],
      "stackable.stack_type": "stacked",
    };

    expect(
      getNativeQuestionVizSettings({
        ...vizSettings,
        "small_multiples.column": "breakout",
      }),
    ).toEqual(vizSettings);
  });

  it("keeps one chart when the user put the groups in one", () => {
    expect(
      getNativeQuestionVizSettings({
        "graph.dimensions": ["periods", "breakout"],
        "small_multiples.column": null,
      }),
    ).toEqual({ "graph.dimensions": ["periods", "breakout"] });
  });
});
