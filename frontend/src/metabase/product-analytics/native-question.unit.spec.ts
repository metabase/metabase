import type { VisualizationSettings } from "metabase-types/api";

import { getNativeQuestionVizSettings } from "./native-question";

describe("getNativeQuestionVizSettings", () => {
  it("turns on the question's own Stack series in place of small multiples", () => {
    expect(
      getNativeQuestionVizSettings({
        "graph.dimensions": ["__mb_periods", "__mb_breakout"],
        "small_multiples.column": "__mb_breakout",
      }),
    ).toEqual({
      "graph.dimensions": ["__mb_periods", "__mb_breakout"],
      "graph.split_panels": true,
    });
  });

  it("doesn't split the chart by series when the small multiples are of another column", () => {
    const vizSettings: VisualizationSettings = {
      "graph.dimensions": ["__mb_period", "__mb_state"],
      "stackable.stack_type": "stacked",
    };

    expect(
      getNativeQuestionVizSettings({
        ...vizSettings,
        "small_multiples.column": "__mb_breakout",
      }),
    ).toEqual(vizSettings);
  });

  it("keeps one chart when the user put the groups in one", () => {
    expect(
      getNativeQuestionVizSettings({
        "graph.dimensions": ["__mb_periods", "__mb_breakout"],
        "small_multiples.column": null,
      }),
    ).toEqual({ "graph.dimensions": ["__mb_periods", "__mb_breakout"] });
  });
});
