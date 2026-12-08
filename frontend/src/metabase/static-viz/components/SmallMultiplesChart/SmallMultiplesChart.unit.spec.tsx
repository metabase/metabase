import { render } from "@testing-library/react";

import { getStaticSmallMultiplesGeometry } from "__support__/static-viz";
import {
  DEFAULT_LEGEND_LINE_HEIGHT,
  LEGEND_PADDING,
} from "metabase/static-viz/components/Legend/constants";
import { StaticVisualization } from "metabase/static-viz/components/StaticVisualization";
import { createStaticRenderingContext } from "metabase/static-viz/lib/rendering-context";
import { STATIC_CARTESIAN_CHART_SIZE } from "metabase/static-viz/lib/utils";
import type {
  CardDisplayType,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import {
  CHART_HEIGHT,
  LABEL_HEIGHT,
  MAX_STATIC_SMALL_MULTIPLES,
  NOTE_HEIGHT,
} from "./layout";

const COLUMNS = [
  createMockColumn({
    name: "plan",
    display_name: "Plan",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "week",
    display_name: "Week",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "state",
    display_name: "State",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "people",
    display_name: "People",
    base_type: "type/Integer",
    semantic_type: "type/Quantity",
    source: "aggregation",
  }),
];

const STATES_BY_PLAN_ROWS: RowValues[] = [
  ["Pro", "Week 1", "new", 3],
  ["Pro", "Week 2", "new", 4],
  ["Pro", "Week 2", "dormant", 1],
  ["Free", "Week 1", "new", 5],
  ["Free", "Week 2", "returning", 6],
];

const STATES_BY_PLAN_SETTINGS: VisualizationSettings = {
  "small_multiples.column": "plan",
  "graph.dimensions": ["week", "state"],
  "graph.metrics": ["people"],
};

const PLANS_SETTINGS: VisualizationSettings = {
  "small_multiples.column": "plan",
  "graph.dimensions": ["week", "plan"],
  "graph.metrics": ["people"],
};

const ONE_ROW_LEGEND_HEIGHT = DEFAULT_LEGEND_LINE_HEIGHT + LEGEND_PADDING * 2;

const createPlanRows = (planCount: number): RowValues[] =>
  Array.from({ length: planCount }, (_, index) => [
    `Plan ${index + 1}`,
    "Week 1",
    "new",
    index + 1,
  ]);

interface SetupOpts {
  rows?: RowValues[];
  settings?: VisualizationSettings;
  display?: CardDisplayType;
  width?: number;
  height?: number;
  fitWithinBounds?: boolean;
}

const setup = ({
  rows = STATES_BY_PLAN_ROWS,
  settings = STATES_BY_PLAN_SETTINGS,
  display = "bar",
  ...size
}: SetupOpts = {}) => {
  const { container } = render(
    <StaticVisualization
      rawSeries={[
        {
          card: createMockCard({ display, visualization_settings: settings }),
          data: createMockDatasetData({ cols: COLUMNS, rows }),
        },
      ]}
      renderingContext={createStaticRenderingContext()}
      {...size}
    />,
  );
  return getStaticSmallMultiplesGeometry(container);
};

describe("StaticVisualization with small multiples", () => {
  it("draws a labeled chart per group, one above another", () => {
    const { imageWidth, imageHeight, chartHeights, chartLabels, notes } =
      setup();

    expect(chartLabels).toEqual(["Pro", "Free"]);
    expect(chartHeights).toEqual([CHART_HEIGHT, CHART_HEIGHT]);
    expect(imageWidth).toBe(STATIC_CARTESIAN_CHART_SIZE.width);
    expect(imageHeight).toBe(
      ONE_ROW_LEGEND_HEIGHT + 2 * (LABEL_HEIGHT + CHART_HEIGHT),
    );
    expect(notes).toEqual([]);
  });

  it("draws one legend, with the series of the whole result", () => {
    const { legendItems } = setup();

    expect(legendItems).toEqual(["new", "dormant", "returning"]);
  });

  it("draws no legend when the groups are the series", () => {
    const { legendItems, imageHeight } = setup({ settings: PLANS_SETTINGS });

    expect(legendItems).toEqual([]);
    expect(imageHeight).toBe(2 * (LABEL_HEIGHT + CHART_HEIGHT));
  });

  it("draws no more charts than the limit, and says how many groups it left out", () => {
    const groupCount = MAX_STATIC_SMALL_MULTIPLES + 3;
    const { chartHeights, imageHeight, notes } = setup({
      rows: createPlanRows(groupCount),
      settings: PLANS_SETTINGS,
    });

    expect(chartHeights).toHaveLength(MAX_STATIC_SMALL_MULTIPLES);
    expect(notes).toEqual([
      `Showing the first ${MAX_STATIC_SMALL_MULTIPLES} of ${groupCount} groups`,
    ]);
    expect(imageHeight).toBe(
      MAX_STATIC_SMALL_MULTIPLES * (LABEL_HEIGHT + CHART_HEIGHT) + NOTE_HEIGHT,
    );
  });

  it("keeps a chart per group when the card has Stack series on", () => {
    const { chartHeights, chartLabels } = setup({
      settings: {
        ...STATES_BY_PLAN_SETTINGS,
        "graph.split_panels": true,
        "stackable.stack_type": "stacked",
      },
    });

    expect(chartHeights).toEqual([CHART_HEIGHT, CHART_HEIGHT]);
    expect(chartLabels).toEqual(["Pro", "Free"]);
  });

  describe("an image that has to fit a box", () => {
    it("draws the charts that stay readable, and says how many groups it left out", () => {
      const { imageHeight, chartHeights, chartLabels, notes } = setup({
        rows: createPlanRows(4),
        settings: PLANS_SETTINGS,
        width: 600,
        height: 400,
        fitWithinBounds: true,
      });

      const chartHeight = (400 - NOTE_HEIGHT) / 2 - LABEL_HEIGHT;
      expect(imageHeight).toBe(400);
      expect(chartHeights).toEqual([chartHeight, chartHeight]);
      expect(chartLabels).toEqual(["Plan 1", "Plan 2"]);
      expect(notes).toEqual(["Showing the first 2 of 4 groups"]);
    });

    it("shares the box between the charts when they all fit", () => {
      const { imageHeight, chartHeights, notes } = setup({
        settings: PLANS_SETTINGS,
        width: 600,
        height: 600,
        fitWithinBounds: true,
      });

      expect(imageHeight).toBe(600);
      expect(chartHeights).toEqual([300 - LABEL_HEIGHT, 300 - LABEL_HEIGHT]);
      expect(notes).toEqual([]);
    });
  });

  describe("a card to draw as one chart", () => {
    it.each<{ name: string; opts: SetupOpts }>([
      {
        name: "has no small multiples setting",
        opts: {
          settings: {
            "graph.dimensions": ["week", "plan"],
            "graph.metrics": ["people"],
          },
        },
      },
      {
        name: "names a column the result lacks",
        opts: {
          settings: { ...PLANS_SETTINGS, "small_multiples.column": "country" },
        },
      },
      {
        name: "has a display without small multiples",
        opts: { settings: PLANS_SETTINGS, display: "row" },
      },
    ])("draws one chart for a card that $name", ({ opts }) => {
      const { chartHeights, legendItems } = setup(opts);

      expect(chartHeights).toEqual([]);
      expect(legendItems).toEqual(["Pro", "Free"]);
    });
  });
});
