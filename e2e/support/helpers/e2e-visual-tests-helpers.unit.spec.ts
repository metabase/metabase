import {
  CHART_STYLE,
  GOAL_LINE_DASH,
  TREND_LINE_WIDTH,
} from "metabase/viz-core";

import {
  E2E_GOAL_LINE_DASH,
  E2E_TIMELINE_EVENT_SELECTION_LINE_WIDTH,
  E2E_TREND_LINE_WIDTH,
} from "./e2e-visual-tests-helpers";

describe("e2e-visual-tests-helpers chart selector constants", () => {
  it("matches the chart constants exported by metabase/viz-core", () => {
    expect(E2E_GOAL_LINE_DASH).toEqual(GOAL_LINE_DASH);
    expect(E2E_TREND_LINE_WIDTH).toBe(TREND_LINE_WIDTH);
    expect(E2E_TIMELINE_EVENT_SELECTION_LINE_WIDTH).toBe(
      CHART_STYLE.timelineEvents.selectionLineWidth,
    );
  });
});
