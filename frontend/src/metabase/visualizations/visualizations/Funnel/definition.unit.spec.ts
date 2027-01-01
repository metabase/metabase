import { checkNotNull } from "metabase/utils/types";
import { getComputedSettings } from "metabase/viz-core";
import {
  createMockDatasetData,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { FUNNEL_CHART_DEFINITION } from "./definition";

describe("FUNNEL_CHART_DEFINITION legend.position", () => {
  const getHidden = checkNotNull(
    FUNNEL_CHART_DEFINITION.settings?.["legend.position"]?.getHidden,
  );
  const series = [createMockSingleSeries({ display: "funnel" })];

  it("should offer the setting on the bar funnel, which has a legend", () => {
    expect(getHidden(series, { "funnel.type": "bar" })).toBe(false);
  });

  it("should hide the setting on the classic funnel, which has no legend", () => {
    expect(getHidden(series, { "funnel.type": "funnel" })).toBe(true);
  });
});

describe("FUNNEL_CHART_DEFINITION field settings", () => {
  it("should be null when the dataset has no suitable columns", () => {
    const series = [
      createMockSingleSeries(
        { display: "funnel" },
        { data: createMockDatasetData({ cols: [], rows: [] }) },
      ),
    ];

    const settings = getComputedSettings(
      checkNotNull(FUNNEL_CHART_DEFINITION.settings),
      series,
      {},
    );

    expect(settings["funnel.dimension"]).toBeNull();
    expect(settings["funnel.metric"]).toBeNull();
    expect(settings["funnel.order_dimension"]).toBeNull();
  });
});
