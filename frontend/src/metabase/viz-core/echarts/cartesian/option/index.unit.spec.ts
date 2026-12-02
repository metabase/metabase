import type { BarSeriesOption } from "echarts/charts";
import { BarChart } from "echarts/charts";
import {
  BrushComponent,
  GridComponent,
  ToolboxComponent,
} from "echarts/components";
import * as echarts from "echarts/core";
import { SVGRenderer } from "echarts/renderers";
import type { XAXisOption, YAXisOption } from "echarts/types/dist/shared";

import { createMockChartContext } from "__support__/echarts";
import type {
  RawSeries,
  SingleSeries,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";

import { DEFAULT_VISUALIZATION_THEME } from "../../../shared/utils/theme";
import type { RenderingContext } from "../../../types";
import { registerEChartsModules } from "../../index";
import { X_AXIS_DATA_KEY } from "../constants/dataset";
import { CHART_STYLE } from "../constants/style";
import { getChartLayout } from "../layout";
import { getCartesianChartModel } from "../model";
import { getBarSeriesDataLabelKey } from "../model/util";

import { buildAxes } from "./axis";
import { buildEChartsSeries } from "./series";

import {
  ensureRoomForLabels,
  getCartesianChartOption,
  getSharedEChartsOptions,
} from "./index";

echarts.use([
  BarChart,
  GridComponent,
  BrushComponent,
  ToolboxComponent,
  SVGRenderer,
]);

const chartWidth = 480;
const chartHeight = 274;
const hasTimelineEvents = false;
const hiddenSeries: string[] = [];

const mockRenderingContext = createMockChartContext();

const seriesFn = jest.fn();

const mockSettings = createMockVisualizationSettings({
  "graph.dimensions": ["Month created"],
  "graph.metrics": ["count"],
  series: seriesFn,
});

const mockSeries: SingleSeries = {
  card: createMockCard(),
  data: createMockDatasetData({
    rows: [
      [1, 200],
      [2, 300],
      [3, 400],
      [4, 500],
    ],
    cols: [
      createMockColumn({ name: "Month created" }),
      createMockColumn({ name: "count" }),
    ],
  }),
};

const mockSeriesWithNegative: SingleSeries = {
  ...mockSeries,
  data: {
    ...mockSeries.data,
    rows: [
      [1, 200],
      [2, 300],
      [3, -150],
      [4, 500],
    ],
  },
};

describe("ensureRoomForLabels", () => {
  const getArgs = (
    rawSeries: RawSeries,
  ): Parameters<typeof ensureRoomForLabels> => {
    const chartModel = getCartesianChartModel(
      rawSeries,
      mockSettings,
      hiddenSeries,
      mockRenderingContext,
    );

    const chartLayout = getChartLayout(
      chartModel,
      mockSettings,
      hasTimelineEvents,
      chartWidth,
      chartHeight,
      mockRenderingContext,
    );

    const axes = buildAxes(
      chartModel,
      chartLayout,
      mockSettings,
      hasTimelineEvents,
      mockRenderingContext,
    );

    const dataSeriesOptions = buildEChartsSeries(
      chartModel,
      mockSettings,
      chartWidth,
      chartLayout,
      mockRenderingContext,
    );

    return [axes, chartModel, chartLayout, dataSeriesOptions] as const;
  };

  const getBoundaryGap = (axis: YAXisOption | XAXisOption) =>
    "boundaryGap" in axis ? axis.boundaryGap : undefined;

  beforeEach(() => {
    seriesFn.mockReturnValue({ display: "bar" });
  });

  it("does not alter the axes if there are no negative values", () => {
    const args = getArgs([mockSeries]);
    const [originalAxes] = args;
    const axes = ensureRoomForLabels(...args);
    expect(axes.xAxis).toBe(originalAxes.xAxis);
    expect(getBoundaryGap(axes.xAxis)).toBe(undefined);
    expect(axes.yAxis.map(getBoundaryGap)).toEqual([undefined]);
  });

  it("does not alter the axes for non-bar charts", () => {
    seriesFn.mockReturnValue({ display: "line" });
    const args = getArgs([mockSeriesWithNegative]);
    const [originalAxes] = args;
    const axes = ensureRoomForLabels(...args);
    expect(axes.xAxis).toBe(originalAxes.xAxis);
    expect(getBoundaryGap(axes.xAxis)).toBe(undefined);
    expect(axes.yAxis.map(getBoundaryGap)).toEqual([undefined]);
  });

  it("adds a lower boundaryGap to the y-axis if there are negative values and it's a bar chart", () => {
    const args = getArgs([mockSeriesWithNegative]);
    const [originalAxes] = args;
    const axes = ensureRoomForLabels(...args);
    expect(axes.xAxis).toBe(originalAxes.xAxis);
    expect(axes.yAxis.map(getBoundaryGap)).toEqual([[0.026, 0]]);
  });
});

describe("empty series", () => {
  it("renders without a lone x-axis and does not crash echarts", () => {
    seriesFn.mockReturnValue({ display: "bar" });
    const renderingContext: RenderingContext = {
      ...mockRenderingContext,
      getColor: () => "#509EE3",
    };
    const chartModel = getCartesianChartModel(
      [mockSeries],
      mockSettings,
      ["1:count"],
      renderingContext,
    );
    const chartLayout = getChartLayout(
      chartModel,
      mockSettings,
      hasTimelineEvents,
      chartWidth,
      chartHeight,
      renderingContext,
    );

    const option = getCartesianChartOption(
      chartModel,
      chartLayout,
      hasTimelineEvents,
      null,
      [],
      mockSettings,
      chartWidth,
      false,
      renderingContext,
    );

    expect(option.xAxis).toEqual([]);
    expect(option.yAxis).toEqual([]);

    const dom = document.createElement("div");
    document.body.appendChild(dom);
    const chart = echarts.init(dom, undefined, {
      renderer: "svg",
      width: 600,
      height: 400,
    });
    expect(() => chart.setOption(option)).not.toThrow();
    chart.dispose();
  });
});

describe("brushSelected / brushEnd ordering", () => {
  it("does not throttle brushSelected in getSharedEChartsOptions", () => {
    const renderingContext = createMockChartContext({
      getColor: () => "#509EE3",
    });
    const { brush } = getSharedEChartsOptions(false, renderingContext);

    expect(brush).not.toHaveProperty("throttleType");
    expect(brush).not.toHaveProperty("throttleDelay");
  });

  it("delivers brushSelected synchronously before brushEnd when throttle is unset", () => {
    const dom = document.createElement("div");
    document.body.appendChild(dom);
    const chart = echarts.init(dom, undefined, {
      renderer: "svg",
      width: 600,
      height: 400,
    });
    chart.setOption({
      animation: false,
      // Unthrottled, matching getSharedEChartsOptions. xAxisIndex is omitted
      // because jsdom never finishes cartesian layout.
      brush: { toolbox: ["lineX"] },
      xAxis: { type: "category", data: ["a", "b", "c", "d", "e"] },
      yAxis: { type: "value" },
      series: [{ type: "bar", data: [1, 2, 3, 4, 5] }],
    });

    const order: string[] = [];
    chart.on("brushSelected", () => {
      order.push("brushSelected");
    });
    chart.on("brushEnd", () => {
      order.push("brushEnd");
    });

    const area = {
      brushType: "lineX" as const,
      range: [100, 300],
      xAxisIndex: 0,
      panelId: "grid--\u0000_ec_\u00000",
    };
    chart.dispatchAction({ type: "brush", areas: [area] });
    chart.dispatchAction({ type: "brushEnd", areas: [area] });

    expect(order).toEqual(["brushSelected", "brushEnd"]);
    chart.dispose();
  });
});

describe("row chart bands", () => {
  beforeAll(() => registerEChartsModules());

  const CATEGORIES = ["Doohickey", "Gadget", "Gizmo", "Widget"];

  // Bars render as `<path d="M{x} {y}l{w} 0l0 {h}l-{w} 0Z">`; returns each
  // series-0 bar's top, length and thickness.
  const getBarRects = (svg: string) =>
    [
      ...svg.matchAll(
        /<path d="M[\d.]+ ([\d.]+)l([\d.]+) 0l0 ([\d.]+)l-[\d.]+ 0Z"[^>]*ecmeta_series_index="0"/g,
      ),
    ].map((match) => ({
      top: Number(match[1]),
      length: Number(match[2]),
      thickness: Number(match[3]),
    }));

  const getRowChartOption = (
    values = CATEGORIES.map((_, index) => 100 * (index + 1)),
    extraSettings: VisualizationSettings = {},
  ) => {
    const renderingContext: RenderingContext = {
      ...mockRenderingContext,
      getColor: () => "#509EE3",
    };
    const rowSettings = createMockVisualizationSettings({
      "graph.dimensions": ["CATEGORY"],
      "graph.metrics": ["count"],
      "graph.x_axis.scale": "ordinal",
      series: () => ({ display: "bar" }),
      ...extraSettings,
    });
    const rawSeries: RawSeries = [
      {
        card: createMockCard({ display: "row" }),
        data: createMockDatasetData({
          rows: CATEGORIES.map((category, index) => [category, values[index]]),
          cols: [
            createMockColumn({ name: "CATEGORY", base_type: "type/Text" }),
            createMockColumn({ name: "count", base_type: "type/Integer" }),
          ],
        }),
      },
    ];
    const chartModel = getCartesianChartModel(
      rawSeries,
      rowSettings,
      hiddenSeries,
      renderingContext,
    );
    const chartLayout = getChartLayout(
      chartModel,
      rowSettings,
      hasTimelineEvents,
      chartWidth,
      chartHeight,
      renderingContext,
    );

    return getCartesianChartOption(
      chartModel,
      chartLayout,
      hasTimelineEvents,
      null,
      [],
      rowSettings,
      chartWidth,
      false,
      renderingContext,
    );
  };

  const renderRowChartBars = (values?: number[]) => {
    const chart = echarts.init(null, null, {
      renderer: "svg",
      ssr: true,
      width: chartWidth,
      height: chartHeight,
    });
    chart.setOption(getRowChartOption(values));
    const bars = getBarRects(chart.renderToSVGString());
    chart.dispose();

    expect(bars).toHaveLength(CATEGORIES.length);
    return { bars, pitch: bars[1].top - bars[0].top };
  };

  it("gives each bar 80% of its category band, like the legacy renderer", () => {
    const { bars, pitch } = renderRowChartBars();

    for (const { thickness } of bars) {
      expect(thickness / pitch).toBeCloseTo(0.8, 2);
    }
  });

  it("keeps half of the category gap clear above the first bar", () => {
    const { bars, pitch } = renderRowChartBars();

    // With no goal label, the plot starts at the base top padding.
    expect((bars[0].top - CHART_STYLE.padding.y) / pitch).toBeCloseTo(0.1, 2);
  });

  it("draws near-zero bars at least 1px long", () => {
    const { bars } = renderRowChartBars([1_000_000, 1, 2, 3]);

    for (const { length } of bars) {
      expect(length).toBeGreaterThanOrEqual(1);
    }
  });

  it("puts value labels at the end of each bar, on the side it grows", () => {
    const option = getRowChartOption([120, -80, 60, -40], {
      "graph.show_values": true,
      series: () => ({ display: "bar", show_series_values: true }),
    });
    // Row charts build an array of series options; the bar series comes first.
    const [barSeries, ...labelSeries] = option.series as BarSeriesOption[];
    const labelFor = (sign: "+" | "-") =>
      labelSeries.find((series) =>
        String(series.id).endsWith(getBarSeriesDataLabelKey("1:count", sign)),
      );

    // The bar's own label only shows on hover, in place of the label series.
    expect(barSeries.label?.position).toBe("outside");
    expect(labelFor("+")?.label?.position).toBe("right");
    expect(labelFor("-")?.label?.position).toBe("left");
    expect(labelFor("-")?.encode).toEqual({
      x: getBarSeriesDataLabelKey("1:count", "-"),
      y: X_AXIS_DATA_KEY,
    });
  });

  const getRowChartAxes = (extraSettings?: VisualizationSettings) => {
    const option = getRowChartOption(undefined, extraSettings);
    // Row charts always build an x axis array, holding the metric axes.
    const [metricAxis] = option.xAxis as XAXisOption[];
    // ...and a one-element y axis array, holding the category axis.
    const [categoryAxis] = option.yAxis as YAXisOption[];
    return { metricAxis, categoryAxis };
  };

  it("puts the categories down the left, first row on top, and the metric along the bottom", () => {
    const { metricAxis, categoryAxis } = getRowChartAxes();

    expect(categoryAxis).toMatchObject({
      type: "category",
      position: "left",
      inverse: true,
    });
    expect(metricAxis.position).toBe("bottom");
  });

  it("draws the metric axis line only while the metric axis is shown", () => {
    const getAxisLine = (isShown: boolean) =>
      getRowChartAxes({ "graph.y_axis.axis_enabled": isShown }).metricAxis
        .axisLine?.show;

    expect(getAxisLine(true)).toBe(true);
    expect(getAxisLine(false)).toBe(false);
  });

  it("gives each rotated axis the tick label margin of the side it's drawn on", () => {
    const { ticks } = DEFAULT_VISUALIZATION_THEME.cartesian;
    const { metricAxis, categoryAxis } = getRowChartAxes();

    expect(metricAxis.axisLabel?.margin).toBe(ticks.marginX);
    expect(categoryAxis.axisLabel?.margin).toBe(ticks.marginY);
  });

  it("puts axis titles as far from their tick labels as upright charts do", () => {
    const { ticks, axisTitle } = DEFAULT_VISUALIZATION_THEME.cartesian;
    const { metricAxis, categoryAxis } = getRowChartAxes();

    // Labels measure 0px wide here, so only the font and margins remain.
    expect(metricAxis.nameGap).toBe(
      ticks.fontSize + ticks.marginX + axisTitle.marginX,
    );
    expect(categoryAxis.nameGap).toBe(ticks.marginY + axisTitle.marginY);
  });

  it("lets ECharts keep metric tick labels inside the chart, but not move axis names", () => {
    expect(getRowChartOption().grid).toMatchObject({
      outerBoundsMode: "auto",
      outerBoundsContain: "axisLabel",
    });
  });
});

describe("chart grid bounds", () => {
  it("keeps upright charts inside the layout's own padding", () => {
    seriesFn.mockReturnValue({ display: "bar" });
    const renderingContext: RenderingContext = {
      ...mockRenderingContext,
      getColor: () => "#509EE3",
    };
    const chartModel = getCartesianChartModel(
      [mockSeries],
      mockSettings,
      hiddenSeries,
      renderingContext,
    );
    const chartLayout = getChartLayout(
      chartModel,
      mockSettings,
      hasTimelineEvents,
      chartWidth,
      chartHeight,
      renderingContext,
    );
    const option = getCartesianChartOption(
      chartModel,
      chartLayout,
      hasTimelineEvents,
      null,
      [],
      mockSettings,
      chartWidth,
      false,
      renderingContext,
    );

    expect(option.grid).toMatchObject({ outerBoundsMode: "none" });
  });
});

describe("line series order", () => {
  beforeAll(() => registerEChartsModules());

  const METRICS = ["y1", "y2", "y3"];
  const renderingContext: RenderingContext = {
    ...mockRenderingContext,
    getColor: () => "#509EE3",
  };

  const getLineChartOption = (metrics: string[]) => {
    const lineSettings = createMockVisualizationSettings({
      "graph.dimensions": ["x"],
      "graph.metrics": metrics,
      "graph.x_axis.scale": "ordinal",
      series: () => ({ display: "line" }),
    });
    const chartModel = getCartesianChartModel(
      [
        {
          card: createMockCard({ display: "line" }),
          data: createMockDatasetData({
            rows: [
              ["foo", 10, 20, 30],
              ["bar", 30, 20, 15],
              ["baz", 20, 10, 30],
            ],
            cols: [
              createMockColumn({ name: "x", base_type: "type/Text" }),
              ...METRICS.map((name) =>
                createMockColumn({ name, base_type: "type/Integer" }),
              ),
            ],
          }),
        },
      ],
      lineSettings,
      hiddenSeries,
      renderingContext,
    );
    const chartLayout = getChartLayout(
      chartModel,
      lineSettings,
      hasTimelineEvents,
      chartWidth,
      chartHeight,
      renderingContext,
    );

    return getCartesianChartOption(
      chartModel,
      chartLayout,
      hasTimelineEvents,
      null,
      [],
      lineSettings,
      chartWidth,
      false,
      renderingContext,
    );
  };

  const getDrawnSeriesIndexes = (svg: string) => [
    ...new Set(
      Array.from(svg.matchAll(/ecmeta_series_index="(\d)"/g), (match) =>
        Number(match[1]),
      ),
    ),
  ];

  it("draws later series above earlier ones after series are reordered", () => {
    const chart = echarts.init(null, null, {
      renderer: "svg",
      ssr: true,
      width: chartWidth,
      height: chartHeight,
    });
    chart.setOption(getLineChartOption(METRICS), { notMerge: true });
    chart.setOption(getLineChartOption(["y3", "y1", "y2"]), {
      notMerge: true,
    });
    const drawnSeriesIndexes = getDrawnSeriesIndexes(chart.renderToSVGString());
    chart.dispose();

    expect(drawnSeriesIndexes).toEqual([0, 1, 2]);
  });
});
