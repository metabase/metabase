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

  it("keeps one chart when the user put the groups in one", () => {
    expect(
      getNativeQuestionVizSettings({
        "graph.dimensions": ["periods", "breakout"],
        "small_multiples.column": null,
      }),
    ).toEqual({ "graph.dimensions": ["periods", "breakout"] });
  });
});
