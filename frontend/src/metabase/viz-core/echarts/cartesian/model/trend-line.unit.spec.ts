import { createMockSeriesModel } from "__support__/echarts";
import { deriveChartShadeColor } from "metabase/ui/colors/accents";
import type { RawSeries, SeriesSettings } from "metabase-types/api";
import {
  createMockColumn,
  createMockDatasetData,
  createMockInsight,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { DEFAULT_VISUALIZATION_THEME } from "../../../shared/utils/theme";
import type {
  ComputedVisualizationSettings,
  RenderingContext,
} from "../../../types";
import { X_AXIS_DATA_KEY } from "../constants/dataset";

import { getTrendLines } from "./trend-line";
import type { ChartDataset, NumericAxisScaleTransforms } from "./types";

const renderingContext: RenderingContext = {
  getColor: (name) => name,
  measureText: () => 0,
  measureTextHeight: () => 0,
  fontFamily: "",
  theme: DEFAULT_VISUALIZATION_THEME,
};

const yAxisScaleTransforms: NumericAxisScaleTransforms = {
  toEChartsAxisValue: (value) => Number(value),
  fromEChartsAxisValue: (value) => value,
};

const SERIES_COLORS: Record<string, string> = {
  count: "#509EE3",
  avg: "#88BF4D",
};

const setup = ({
  seriesSettings = {},
  metrics = ["count", "avg"],
}: {
  seriesSettings?: Record<string, SeriesSettings>;
  metrics?: string[];
} = {}) => {
  const rawSeries: RawSeries = [
    createMockSingleSeries(
      {
        visualization_settings: {
          "graph.show_trendline": true,
        },
      },
      {
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "month" }),
            ...metrics.map((name) => createMockColumn({ name })),
          ],
          insights: metrics.map((name) =>
            createMockInsight({ col: name, slope: 1, offset: 0 }),
          ),
        }),
      },
    ),
  ];

  const seriesModels = metrics.map((name) =>
    createMockSeriesModel({
      dataKey: name,
      cardId: 1,
      column: createMockColumn({ name }),
      color: SERIES_COLORS[name],
    }),
  );

  const chartDataset: ChartDataset = [
    { [X_AXIS_DATA_KEY]: "2024-01-01", count: 1, avg: 2 },
    { [X_AXIS_DATA_KEY]: "2024-02-01", count: 2, avg: 4 },
  ];

  const settings: ComputedVisualizationSettings = {
    "graph.show_trendline": true,
    "graph.y_axis.auto_range": true,
    series: (key) => seriesSettings[key.card._seriesKey ?? ""] ?? {},
  };

  return getTrendLines(
    rawSeries,
    [null, null],
    yAxisScaleTransforms,
    seriesModels,
    chartDataset,
    settings,
    [],
    renderingContext,
  );
};

describe("getTrendLines", () => {
  const CUSTOM_COLOR = "#ED6E6E";

  it("should use the darker variant of each series color by default", () => {
    const trendLinesModel = setup();

    expect(trendLinesModel?.seriesModels.map((series) => series.color)).toEqual(
      [deriveChartShadeColor("#509EE3"), deriveChartShadeColor("#88BF4D")],
    );
  });

  it("should default to a solid line", () => {
    expect(
      setup({ metrics: ["count"] })?.seriesModels.map((series) => series.style),
    ).toEqual(["solid"]);
    expect(setup()?.seriesModels.map((series) => series.style)).toEqual([
      "solid",
      "solid",
    ]);
  });

  it("should use the series color and style for a single series", () => {
    const trendLinesModel = setup({
      metrics: ["count"],
      seriesSettings: {
        count: { "trendline.color": CUSTOM_COLOR, "trendline.style": "dashed" },
      },
    });

    expect(trendLinesModel?.seriesModels.map((series) => series.color)).toEqual(
      [CUSTOM_COLOR],
    );
    expect(trendLinesModel?.seriesModels.map((series) => series.style)).toEqual(
      ["dashed"],
    );
  });

  it("should use per-series color and style with multiple series", () => {
    const trendLinesModel = setup({
      seriesSettings: {
        count: { "trendline.color": CUSTOM_COLOR, "trendline.style": "dotted" },
      },
    });

    expect(trendLinesModel?.seriesModels.map((series) => series.color)).toEqual(
      [CUSTOM_COLOR, deriveChartShadeColor("#88BF4D")],
    );
    expect(trendLinesModel?.seriesModels.map((series) => series.style)).toEqual(
      ["dotted", "solid"],
    );
  });

  it("should keep a series customization when the chart gains or loses series", () => {
    const seriesSettings = {
      count: { "trendline.color": CUSTOM_COLOR, "trendline.style": "dotted" },
    } as const;

    const single = setup({ metrics: ["count"], seriesSettings });
    const multiple = setup({ metrics: ["count", "avg"], seriesSettings });

    expect(single?.seriesModels[0]).toMatchObject({
      color: CUSTOM_COLOR,
      style: "dotted",
    });
    expect(multiple?.seriesModels[0]).toMatchObject({
      color: CUSTOM_COLOR,
      style: "dotted",
    });
  });

  it("should fit the trend line to the client-aggregated data when a breakout is removed in viz settings (metabase#89153)", () => {
    const monthCol = createMockColumn({ name: "CREATED_AT" });
    const categoryCol = createMockColumn({ name: "CATEGORY" });
    const countCol = createMockColumn({ name: "count" });

    const d1 = "2024-01-01T00:00:00Z";
    const d2 = "2024-01-11T00:00:00Z";
    const d3 = "2024-01-21T00:00:00Z";

    // Backend insight was fitted to un-aggregated per-category rows (100, 200, 300),
    // which is half of the summed daily values plotted on screen (200, 400, 600).
    const rawSeries: RawSeries = [
      createMockSingleSeries(
        {
          id: 1,
          visualization_settings: {
            "graph.dimensions": ["CREATED_AT"],
            "graph.metrics": ["count"],
            "graph.show_trendline": true,
          },
        },
        {
          data: createMockDatasetData({
            cols: [monthCol, categoryCol, countCol],
            rows: [
              [d1, "Doohickey", 100],
              [d1, "Gadget", 100],
              [d2, "Doohickey", 200],
              [d2, "Gadget", 200],
              [d3, "Doohickey", 300],
              [d3, "Gadget", 300],
            ],
            insights: [
              createMockInsight({
                col: "count",
                // Fitted to the un-summed rows (100 -> 200 -> 300)
                slope: 100 / 10,
                offset: 100 - (100 / 10) * (Date.parse(d1) / 86_400_000),
              }),
            ],
          }),
        },
      ),
    ];

    const seriesModels = [
      createMockSeriesModel({
        dataKey: "1:count",
        cardId: 1,
        column: countCol,
        color: SERIES_COLORS.count,
      }),
    ];

    // After removing CATEGORY in viz settings, getJoinedCardsDataset sums per month
    const chartDataset: ChartDataset = [
      { [X_AXIS_DATA_KEY]: d1, "1:count": 200 },
      { [X_AXIS_DATA_KEY]: d2, "1:count": 400 },
      { [X_AXIS_DATA_KEY]: d3, "1:count": 600 },
    ];

    const settings: ComputedVisualizationSettings = {
      "graph.dimensions": ["CREATED_AT"],
      "graph.metrics": ["count"],
      "graph.show_trendline": true,
      "graph.y_axis.auto_range": true,
      series: () => ({}),
    };

    const trendLinesModel = getTrendLines(
      rawSeries,
      [null, null],
      yAxisScaleTransforms,
      seriesModels,
      chartDataset,
      settings,
      [],
      renderingContext,
    );

    const trendValues = trendLinesModel?.dataset.map(
      (datum) => datum["1:count_trend"],
    );

    expect(trendValues?.[0]).toBeCloseTo(200, 0);
    expect(trendValues?.[1]).toBeCloseTo(400, 0);
    expect(trendValues?.[2]).toBeCloseTo(600, 0);
  });

  it("should not double-apply column scale when fitting client-aggregated trend lines (metabase#89153)", () => {
    const monthCol = createMockColumn({ name: "CREATED_AT" });
    const categoryCol = createMockColumn({ name: "CATEGORY" });
    const countCol = createMockColumn({ name: "count" });

    const d1 = "2024-01-01T00:00:00Z";
    const d2 = "2024-01-11T00:00:00Z";
    const d3 = "2024-01-21T00:00:00Z";

    const rawSeries: RawSeries = [
      createMockSingleSeries(
        { id: 1 },
        {
          data: createMockDatasetData({
            cols: [monthCol, categoryCol, countCol],
            rows: [
              [d1, "A", 10],
              [d1, "B", 10],
              [d2, "A", 20],
              [d2, "B", 20],
              [d3, "A", 30],
              [d3, "B", 30],
            ],
            insights: [
              createMockInsight({ col: "count", slope: 1, offset: 0 }),
            ],
          }),
        },
      ),
    ];

    const seriesModels = [
      createMockSeriesModel({
        dataKey: "1:count",
        cardId: 1,
        column: countCol,
        color: SERIES_COLORS.count,
      }),
    ];

    const unscaledDataset: ChartDataset = [
      { [X_AXIS_DATA_KEY]: d1, "1:count": 20 },
      { [X_AXIS_DATA_KEY]: d2, "1:count": 40 },
      { [X_AXIS_DATA_KEY]: d3, "1:count": 60 },
    ];

    const scaledChartDataset: ChartDataset = [
      { [X_AXIS_DATA_KEY]: d1, "1:count": 200 },
      { [X_AXIS_DATA_KEY]: d2, "1:count": 400 },
      { [X_AXIS_DATA_KEY]: d3, "1:count": 600 },
    ];

    const settings: ComputedVisualizationSettings = {
      "graph.dimensions": ["CREATED_AT"],
      "graph.metrics": ["count"],
      "graph.show_trendline": true,
      "graph.y_axis.auto_range": true,
      column: () => ({ scale: 10 }),
      series: () => ({}),
    };

    const trendLinesModel = getTrendLines(
      rawSeries,
      [null, null],
      yAxisScaleTransforms,
      seriesModels,
      scaledChartDataset,
      settings,
      [],
      renderingContext,
      undefined,
      unscaledDataset,
    );

    const trendValues = trendLinesModel?.dataset.map(
      (datum) => datum["1:count_trend"],
    );

    expect(trendValues?.[0]).toBeCloseTo(200, 0);
    expect(trendValues?.[1]).toBeCloseTo(400, 0);
    expect(trendValues?.[2]).toBeCloseTo(600, 0);
  });

  it("should omit the trend line if client aggregation leaves fewer than two distinct dates (metabase#89153)", () => {
    const monthCol = createMockColumn({ name: "CREATED_AT" });
    const categoryCol = createMockColumn({ name: "CATEGORY" });
    const countCol = createMockColumn({ name: "count" });
    const d1 = "2024-01-01T00:00:00Z";

    const rawSeries: RawSeries = [
      createMockSingleSeries(
        { id: 1 },
        {
          data: createMockDatasetData({
            cols: [monthCol, categoryCol, countCol],
            rows: [
              [d1, "A", 10],
              [d1, "B", 20],
            ],
            insights: [
              createMockInsight({ col: "count", slope: 1, offset: 0 }),
            ],
          }),
        },
      ),
    ];

    const seriesModels = [
      createMockSeriesModel({
        dataKey: "1:count",
        cardId: 1,
        column: countCol,
        color: SERIES_COLORS.count,
      }),
    ];

    const chartDataset: ChartDataset = [
      { [X_AXIS_DATA_KEY]: d1, "1:count": 30 },
    ];

    const settings: ComputedVisualizationSettings = {
      "graph.dimensions": ["CREATED_AT"],
      "graph.metrics": ["count"],
      "graph.show_trendline": true,
      "graph.y_axis.auto_range": true,
      series: () => ({}),
    };

    const trendLinesModel = getTrendLines(
      rawSeries,
      [null, null],
      yAxisScaleTransforms,
      seriesModels,
      chartDataset,
      settings,
      [],
      renderingContext,
    );

    expect(trendLinesModel).toBeUndefined();
  });
});
