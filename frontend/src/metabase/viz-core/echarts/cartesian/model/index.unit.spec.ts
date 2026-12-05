import type { DatasetColumn, SingleSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockInsight,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";

import { DEFAULT_VISUALIZATION_THEME } from "../../../shared/utils/theme";
import type {
  CartesianChartSize,
  ComputedVisualizationSettings,
  RenderingContext,
} from "../../../types";
import { getScatterPlotModel } from "../scatter/model";
import { getWaterfallChartModel } from "../waterfall/model";

import { getCardsReferencedColumns, getCartesianChartModel } from "./index";

describe.each([
  { display: "bar", getModel: getCartesianChartModel },
  { display: "scatter", getModel: getScatterPlotModel },
  { display: "waterfall", getModel: getWaterfallChartModel },
] as const)("$display chart label formatting", ({ display, getModel }) => {
  const renderingContext: RenderingContext = {
    getColor: (name) => name,
    measureText: () => 10,
    measureTextHeight: () => 10,
    fontFamily: "",
    theme: DEFAULT_VISUALIZATION_THEME,
  };

  const buildModel = (
    formatting: "auto" | "compact" | "full" | undefined,
    cartesianSize?: CartesianChartSize,
    showValues = false,
    extraSettings: Partial<ComputedVisualizationSettings> = {},
  ) => {
    const dimensionColumn = createMockColumn({
      name: "bucket",
      base_type: "type/Integer",
    });
    const metricColumn = createMockColumn({
      name: "count",
      base_type: "type/Integer",
      semantic_type: "type/Quantity",
    });

    return getModel(
      [
        {
          card: createMockCard({ id: 1, display }),
          data: createMockDatasetData({
            cols: [dimensionColumn, metricColumn],
            rows: [
              [1, 1000],
              [2, 2000],
            ],
          }),
        },
      ],
      createMockVisualizationSettings({
        "graph.dimensions": [dimensionColumn.name],
        "graph.metrics": [metricColumn.name],
        "graph.x_axis.scale": "ordinal",
        "graph.y_axis.scale": "linear",
        "graph.label_value_formatting": formatting,
        "graph.show_values": showValues,
        column: (column: DatasetColumn) => ({ column }),
        series: () => ({ display, show_series_values: true }),
        ...extraSettings,
      }),
      [],
      { ...renderingContext, cartesianSize },
    );
  };

  it.each(["auto", "compact", undefined] as const)(
    "uses compact axis labels on small charts with %s formatting",
    (formatting) => {
      const model = buildModel(formatting, "small");

      expect(model.leftAxisModel?.formatter(1000)).toBe("1.0k");
      expect(model.leftAxisModel?.formatGoal(1000)).toBe("1,000");
    },
  );

  it.each(["small", "medium", "large", "fullscreen", undefined] as const)(
    "derives responsive ticks and default formatting from the %s size tier",
    (cartesianSize) => {
      const model = buildModel("auto", cartesianSize);
      const isResponsive =
        cartesianSize === "small" ||
        cartesianSize === "medium" ||
        cartesianSize === "large";

      expect(model.leftAxisModel?.hasResponsiveTicks).toBe(isResponsive);
      expect(model.leftAxisModel?.formatter(1000)).toBe(
        isResponsive ? "1.0k" : "1,000",
      );
    },
  );

  it("preserves explicit full formatting on small charts", () => {
    const model = buildModel("full", "small", true);

    expect(model.leftAxisModel?.formatter(1000)).toBe("1,000");
  });

  it.each([false, true])(
    "preserves automatic formatting on large charts with show values set to %s",
    (showValues) => {
      const model = buildModel("auto", undefined, showValues);

      expect(model.leftAxisModel?.formatter(1000)).toBe("1,000");
    },
  );

  it("preserves explicit compact formatting on large charts", () => {
    const model = buildModel("compact", "large");

    expect(model.leftAxisModel?.formatter(1000)).toBe("1.0k");
  });

  if (display !== "scatter") {
    it.each([
      { formatting: "auto", expected: "1.0k" },
      { formatting: "compact", expected: "1.0k" },
      { formatting: "full", expected: "1,000" },
    ] as const)(
      "uses $formatting formatting for small chart data labels",
      ({ formatting, expected }) => {
        const model = buildModel(formatting, "small", true);
        const formatter =
          "waterfallLabelFormatter" in model
            ? model.waterfallLabelFormatter
            : model.seriesLabelsFormatters[model.seriesModels[0].dataKey];

        expect(formatter?.(1000)).toBe(expected);
      },
    );
  }

  if (display === "bar") {
    it("uses compact small chart stack totals with automatic formatting", () => {
      const model = buildModel("auto", "small", true, {
        "stackable.stack_type": "stacked",
        "graph.show_stack_values": "total",
      });

      const formatter =
        "stackedLabelsFormatters" in model
          ? model.stackedLabelsFormatters.bar
          : undefined;

      expect(formatter?.(1000)).toBe("1.0k");
    });
  }
});

describe("getCardsReferencedColumns", () => {
  const dimensionA = createMockColumn({
    name: "created_at",
    base_type: "type/DateTime",
    source: "breakout",
  });
  const metricA = createMockColumn({
    name: "count",
    base_type: "type/Integer",
    source: "aggregation",
  });
  const extraA = createMockColumn({ name: "extra_a" });
  const dimensionB = createMockColumn({
    name: "category",
    base_type: "type/Text",
    source: "breakout",
  });
  const metricB = createMockColumn({
    name: "sum",
    base_type: "type/Integer",
    source: "aggregation",
  });
  const extraB = createMockColumn({ name: "extra_b" });

  const cardA: SingleSeries = {
    card: createMockCard({
      id: 1,
      visualization_settings: {
        "graph.dimensions": ["created_at"],
        "graph.metrics": ["count"],
      },
    }),
    data: createMockDatasetData({
      cols: [dimensionA, metricA, extraA],
      rows: [["2024", 1, "x"]],
    }),
  };
  const cardB: SingleSeries = {
    card: createMockCard({
      id: 2,
      visualization_settings: {
        "graph.dimensions": ["category"],
        "graph.metrics": ["sum"],
      },
    }),
    data: createMockDatasetData({
      cols: [dimensionB, metricB, extraB],
      rows: [["a", 2, "y"]],
    }),
  };

  it("uses the passed-in settings for a single-card series", () => {
    const settings: ComputedVisualizationSettings = {
      "graph.dimensions": ["created_at"],
      "graph.metrics": ["count"],
    };
    expect(getCardsReferencedColumns([cardA], settings)).toEqual([
      [dimensionA, metricA],
    ]);
  });

  it("uses each card's own visualization_settings when multiple cards are combined", () => {
    // Computed settings only reflect the first card, but each card needs to
    // resolve against its own stored settings so referenced columns are
    // correct per card.
    const computedSettings: ComputedVisualizationSettings = {
      "graph.dimensions": ["created_at"],
      "graph.metrics": ["count"],
    };
    expect(getCardsReferencedColumns([cardA, cardB], computedSettings)).toEqual(
      [
        [dimensionA, metricA],
        [dimensionB, metricB],
      ],
    );
  });
});

describe("goal formatting on a normalized stacked chart", () => {
  it("formats a goal of 50 on a 100% stacked bar as 50%", () => {
    const dimensionColumn = createMockColumn({
      name: "bucket",
      base_type: "type/Integer",
    });
    const countColumn = createMockColumn({
      name: "count",
      base_type: "type/Integer",
    });
    const sumColumn = createMockColumn({
      name: "sum",
      base_type: "type/Integer",
    });

    const model = getCartesianChartModel(
      [
        {
          card: createMockCard({ id: 1, display: "bar" }),
          data: createMockDatasetData({
            cols: [dimensionColumn, countColumn, sumColumn],
            rows: [
              [1, 10, 30],
              [2, 20, 20],
            ],
          }),
        },
      ],
      createMockVisualizationSettings({
        "graph.dimensions": [dimensionColumn.name],
        "graph.metrics": [countColumn.name, sumColumn.name],
        "graph.x_axis.scale": "ordinal",
        "graph.y_axis.scale": "linear",
        "stackable.stack_type": "normalized",
        column: (column: DatasetColumn) => ({ column }),
        series: () => ({ display: "bar" }),
      }),
      [],
      {
        getColor: (name) => name,
        measureText: () => 10,
        measureTextHeight: () => 10,
        fontFamily: "",
        theme: DEFAULT_VISUALIZATION_THEME,
      },
    );

    expect(model.leftAxisModel?.formatGoal(50)).toBe("50%");
  });
});

describe("trend lines", () => {
  it("fits and evaluates client-aggregated trend lines in matching time coordinates for non-UTC hourly series (metabase#89153)", () => {
    const hourCol = createMockColumn({
      name: "CREATED_AT",
      base_type: "type/DateTimeWithLocalTZ",
      effective_type: "type/DateTimeWithLocalTZ",
      unit: "hour",
    });
    const categoryCol = createMockColumn({
      name: "CATEGORY",
      base_type: "type/Text",
    });
    const countCol = createMockColumn({
      name: "count",
      base_type: "type/Integer",
      semantic_type: "type/Quantity",
    });

    const h1 = "2024-01-01T00:00:00+05:30";
    const h2 = "2024-01-01T01:00:00+05:30";
    const h3 = "2024-01-01T02:00:00+05:30";

    const model = getCartesianChartModel(
      [
        {
          card: createMockCard({ id: 1, display: "line" }),
          data: createMockDatasetData({
            results_timezone: "Asia/Kolkata",
            cols: [hourCol, categoryCol, countCol],
            rows: [
              [h1, "A", 10],
              [h1, "B", 10],
              [h2, "A", 20],
              [h2, "B", 20],
              [h3, "A", 30],
              [h3, "B", 30],
            ],
            insights: [
              createMockInsight({ col: "count", slope: 1, offset: 0 }),
            ],
          }),
        },
      ],
      createMockVisualizationSettings({
        "graph.dimensions": ["CREATED_AT"],
        "graph.metrics": ["count"],
        "graph.x_axis.scale": "timeseries",
        "graph.y_axis.scale": "linear",
        "graph.y_axis.auto_range": true,
        "graph.show_trendline": true,
        column: (column: DatasetColumn) => ({ column }),
        series: () => ({ display: "line" }),
      }),
      [],
      {
        getColor: (name) => name,
        measureText: () => 10,
        measureTextHeight: () => 10,
        fontFamily: "",
        theme: DEFAULT_VISUALIZATION_THEME,
      },
    );

    const trendValues = model.trendLinesModel?.dataset.map(
      (datum) => datum["1:count_trend"],
    );

    expect(trendValues?.[0]).toBeCloseTo(20, 3);
    expect(trendValues?.[1]).toBeCloseTo(40, 3);
    expect(trendValues?.[2]).toBeCloseTo(60, 3);
  });
});
