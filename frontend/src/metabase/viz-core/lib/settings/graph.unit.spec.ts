import _ from "underscore";

import { checkNotNull } from "metabase/utils/types";
import type {
  SeriesSettings,
  VisualizationDisplay,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockInsight,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import type { LegacySeriesSettingsObjectKey } from "../../echarts/cartesian/model/types";
import type { ComputedVisualizationSettings } from "../../types";
import { getComputedSettings } from "../settings";

import {
  GRAPH_AXIS_SETTINGS,
  GRAPH_DATA_SETTINGS,
  GRAPH_DISPLAY_VALUES_SETTINGS,
  GRAPH_TREND_SETTINGS,
  STACKABLE_SETTINGS,
  TOOLTIP_SETTINGS,
  getDefaultDimensionLabel,
} from "./graph";

describe("STACKABLE_SETTINGS", () => {
  describe("stackable.stack_type", () => {
    describe("getDefault", () => {
      const getDefault = checkNotNull(
        STACKABLE_SETTINGS["stackable.stack_type"]?.getDefault,
      );

      it("should return stacked if area chart has more than 1 metric", () => {
        const value = getDefault(
          [createMockSingleSeries({ display: "area" })],
          {
            "graph.metrics": ["foo", "bar"],
            "graph.dimensions": [],
          },
        );

        expect(value).toBe("stacked");
      });

      it("should return stacked if area chart has more than 1 dimension", () => {
        const value = getDefault(
          [createMockSingleSeries({ display: "area" })],
          {
            "graph.metrics": [],
            "graph.dimensions": ["foo", "bar"],
          },
        );

        expect(value).toBe("stacked");
      });

      it("should return null if area chart has 1 metric and 1 dimension", () => {
        const value = getDefault(
          [createMockSingleSeries({ display: "area" })],
          {
            "graph.metrics": ["foo"],
            "graph.dimensions": ["bar"],
          },
        );

        expect(value).toBeNull();
      });

      it("should return the legacy 'stackable.stacked' value if present", () => {
        const value = getDefault(
          [createMockSingleSeries({ display: "area" })],
          {
            "stackable.stacked": "normalized",
            "graph.metrics": ["foo", "bar"],
            "graph.dimensions": ["bar"],
          },
        );

        expect(value).toBe("normalized");
      });
    });

    describe("isValid", () => {
      const isValid = checkNotNull(
        STACKABLE_SETTINGS["stackable.stack_type"]?.isValid,
      );

      it("should be valid even on cards with display=line when there are stackable series (metabase#45182)", () => {
        const result = isValid(
          [
            createMockSingleSeries({ id: 1, display: "line" }),
            createMockSingleSeries({ id: 2, display: "line" }),
            createMockSingleSeries({ id: 3, display: "line" }),
          ],
          {
            series: (series) => ({
              display: series.card.id === 1 ? "line" : "bar",
            }),
            "stackable.stack_type": "stacked",
            "graph.show_values": false,
          },
        );

        expect(result).toBe(true);
      });

      it("should not be valid when there is less than two stackable series", () => {
        const result = isValid(
          [
            createMockSingleSeries({ id: 1, display: "bar" }),
            createMockSingleSeries({ id: 2, display: "bar" }),
            createMockSingleSeries({ id: 3, display: "bar" }),
          ],
          {
            series: (series) => ({
              display: series.card.id === 1 ? "bar" : "line",
            }),
            "stackable.stack_type": "stacked",
            "graph.show_values": false,
          },
        );

        expect(result).toBe(false);
      });
    });
  });
});

describe("GRAPH_DATA_SETTINGS", () => {
  const getComputedGraphSettings = (
    storedSettings: VisualizationSettings,
    breakoutNames: string[],
  ) =>
    getComputedSettings(
      GRAPH_DATA_SETTINGS,
      [
        createMockSingleSeries(
          createMockCard({
            display: "bar",
            visualization_settings: storedSettings,
          }),
          createMockDataset({
            data: createMockDatasetData({
              cols: [
                ...breakoutNames.map((name) =>
                  createMockColumn({
                    name,
                    source: "breakout",
                    base_type: "type/Text",
                    effective_type: "type/Text",
                  }),
                ),
                ...["count", "sum"].map((name) =>
                  createMockColumn({
                    name,
                    source: "aggregation",
                    base_type: "type/Integer",
                    effective_type: "type/Integer",
                  }),
                ),
              ],
            }),
          }),
        ),
      ],
      storedSettings,
    );

  it("should keep selected metrics when stored dimension is removed (metabase#42540)", () => {
    const settings = getComputedGraphSettings(
      { "graph.dimensions": ["CATEGORY"], "graph.metrics": ["count"] },
      ["VENDOR"],
    );
    expect(settings["graph.dimensions"]).toEqual(["VENDOR"]);
    expect(settings["graph.metrics"]).toEqual(["count"]);
  });

  it("should keep remaining dimension order when stored series dimension is removed", () => {
    const settings = getComputedGraphSettings(
      {
        "graph.dimensions": ["VENDOR", "CATEGORY"],
        "graph.metrics": ["count"],
      },
      ["TITLE", "VENDOR"],
    );
    expect(settings["graph.dimensions"]).toEqual(["VENDOR", "TITLE"]);
    expect(settings["graph.metrics"]).toEqual(["count"]);
  });

  it("should keep series dimension and series order when stored x-axis dimension is replaced", () => {
    const seriesOrder = [
      { key: "V1", name: "V1", color: "#509EE3", enabled: true },
      { key: "V2", name: "V2", color: "#88BF4D", enabled: false },
    ];
    const storedSettings: VisualizationSettings = {
      "graph.dimensions": ["CATEGORY", "VENDOR"],
      "graph.metrics": ["count"],
      "graph.series_order_dimension": "VENDOR",
      "graph.series_order": seriesOrder,
    };
    const settings = getComputedSettings(
      GRAPH_DATA_SETTINGS,
      [
        createMockSingleSeries(
          createMockCard({
            display: "bar",
            visualization_settings: storedSettings,
          }),
          createMockDataset({
            data: createMockDatasetData({
              cols: [
                ...["TITLE", "VENDOR"].map((name) =>
                  createMockColumn({
                    name,
                    source: "breakout",
                    base_type: "type/Text",
                    effective_type: "type/Text",
                  }),
                ),
                createMockColumn({
                  name: "count",
                  source: "aggregation",
                  base_type: "type/Integer",
                  effective_type: "type/Integer",
                }),
              ],
              rows: ["t1", "t2"].flatMap((title) => [
                [title, "V1", 1],
                [title, "V2", 2],
              ]),
            }),
          }),
        ),
      ],
      storedSettings,
    );
    expect(settings["graph.dimensions"]).toEqual(["TITLE", "VENDOR"]);
    expect(settings["graph.series_order"]).toEqual([
      expect.objectContaining({ key: "V1", enabled: true }),
      expect.objectContaining({ key: "V2", enabled: false }),
    ]);
  });

  it("should reset scatter metric that becomes dimension when stored dimension is removed", () => {
    const storedSettings: VisualizationSettings = {
      "graph.dimensions": ["X"],
      "graph.metrics": ["P"],
    };
    const settings = getComputedSettings(
      GRAPH_DATA_SETTINGS,
      [
        createMockSingleSeries(
          createMockCard({
            display: "scatter",
            visualization_settings: storedSettings,
          }),
          createMockDataset({
            data: createMockDatasetData({
              cols: ["P", "Q"].map((name) =>
                createMockColumn({
                  name,
                  base_type: "type/Float",
                  effective_type: "type/Float",
                }),
              ),
              rows: [[1, 2]],
            }),
          }),
        ),
      ],
      storedSettings,
    );
    expect(settings["graph.dimensions"]).toContain("P");
    expect(settings["graph.metrics"]).toEqual(["Q"]);
  });
});

describe("getDefaultDimensionLabel", () => {
  it("should return null when no series", () => {
    const label = getDefaultDimensionLabel([]);
    expect(label).toBeNull();
  });

  it("should return the dimension label when 1 series", () => {
    const label = getDefaultDimensionLabel([
      createMockSingleSeries(
        createMockCard(),
        createMockDataset({
          data: createMockDatasetData({
            cols: [createMockColumn({ display_name: "foo" })],
          }),
        }),
      ),
    ]);
    expect(label).toBe("foo");
  });

  it("should return the first dimension label when >1 series", () => {
    const label = getDefaultDimensionLabel([
      createMockSingleSeries(
        createMockCard(),
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({ display_name: "foo" }),
              createMockColumn({ display_name: "bar" }),
            ],
          }),
        }),
      ),
    ]);
    expect(label).toBe("foo");
  });
});

describe("GRAPH_AXIS_SETTINGS", () => {
  describe("graph.y_axis.unpin_from_zero", () => {
    it.each([
      {
        display: "scatter" as const,
        expectedHidden: false,
      },
      {
        display: "line" as const,
        expectedHidden: false,
      },
      {
        display: "area" as const,
        expectedHidden: true,
      },
      {
        display: "bar" as const,
        expectedHidden: true,
      },
      {
        display: "combo" as const,
        expectedHidden: false,
      },
      {
        display: "waterfall" as const,
        expectedHidden: true,
      },
    ])(
      "should be visible on all display types except waterfall",
      ({ display, expectedHidden }) => {
        const getHidden = checkNotNull(
          GRAPH_AXIS_SETTINGS["graph.y_axis.unpin_from_zero"]?.getHidden,
        );
        const isHidden = getHidden([createMockSingleSeries({ display })], {
          "graph.metrics": ["foo"],
          "graph.dimensions": ["bar"],
          "graph.y_axis.auto_range": true,
          series: () => ({ display }),
        });
        expect(isHidden).toBe(expectedHidden);
      },
    );

    it("should be hidden when auto_range is disabled", () => {
      const getHidden = checkNotNull(
        GRAPH_AXIS_SETTINGS["graph.y_axis.unpin_from_zero"]?.getHidden,
      );
      const isHidden = getHidden(
        [createMockSingleSeries({ display: "line" })],
        {
          "graph.metrics": ["foo"],
          "graph.dimensions": ["bar"],
          "graph.y_axis.auto_range": false,
          series: () => ({ display: "line" }),
        },
      );
      expect(isHidden).toBe(true);
    });

    it("should be hidden when line visualization has overriding series display settings", () => {
      const getHidden = checkNotNull(
        GRAPH_AXIS_SETTINGS["graph.y_axis.unpin_from_zero"]?.getHidden,
      );
      const isHidden = getHidden(
        [createMockSingleSeries({ display: "line" })],
        {
          "graph.metrics": ["foo"],
          "graph.dimensions": ["bar"],
          "graph.y_axis.auto_range": false,
          series: () => ({ display: "bar" }),
        },
      );
      expect(isHidden).toBe(true);
    });

    it.each([
      {
        display: "scatter" as const,
        expectedDefault: true,
      },
      {
        display: "line" as const,
        expectedDefault: false,
      },
      {
        display: "bar" as const,
        expectedDefault: false,
      },
      {
        display: "combo" as const,
        expectedDefault: false,
      },
    ])(
      "should be enabled by default on scatter charts",
      ({ display, expectedDefault }) => {
        const getDefault = checkNotNull(
          GRAPH_AXIS_SETTINGS["graph.y_axis.unpin_from_zero"]?.getDefault,
        );
        const isEnabled = getDefault([createMockSingleSeries({ display })], {
          "graph.metrics": ["foo"],
          "graph.dimensions": ["bar"],
          "graph.y_axis.auto_range": true,
          series: () => ({ display }),
        });
        expect(isEnabled).toBe(expectedDefault);
      },
    );
  });

  describe("the y-axis label fields", () => {
    const isLeftLabelHidden = checkNotNull(
      GRAPH_AXIS_SETTINGS["graph.y_axis.title_text"]?.getHidden,
    );
    const isRightLabelHidden = checkNotNull(
      GRAPH_AXIS_SETTINGS["graph.y_axis.right.title_text"]?.getHidden,
    );

    const MONTH_COLUMN = "month";
    const REVENUE_COLUMN = "revenue";
    const ORDERS_COLUMN = "orders";

    // Revenue and orders live on ranges three orders of magnitude apart, which
    // is what makes the automatic split kick in.
    const createTwoMetricSeries = () => [
      createMockSingleSeries(
        createMockCard({ display: "line" }),
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({
                name: MONTH_COLUMN,
                display_name: "Month",
                base_type: "type/Text",
              }),
              createMockColumn({
                name: REVENUE_COLUMN,
                display_name: "Revenue",
                base_type: "type/Number",
              }),
              createMockColumn({
                name: ORDERS_COLUMN,
                display_name: "Orders",
                base_type: "type/Number",
              }),
            ],
            rows: [
              ["Jan", 1, 900],
              ["Feb", 2, 1000],
            ],
          }),
        }),
      ),
    ];

    const splitSettings = {
      "graph.dimensions": [MONTH_COLUMN],
      "graph.metrics": [REVENUE_COLUMN, ORDERS_COLUMN],
      "graph.y_axis.auto_split": true,
    };

    it.each([
      {
        name: "a single-metric chart",
        settings: { ...splitSettings, "graph.metrics": [REVENUE_COLUMN] },
      },
      {
        // The only axis is on the right, and the shared field labels it.
        name: "a chart with every series pinned right",
        settings: {
          ...splitSettings,
          "graph.y_axis.auto_split": false,
          series: () => ({ axis: "right" as const }),
        },
      },
      {
        // Split panels draw one shared label from the left axis model.
        name: "split panels",
        settings: { ...splitSettings, "graph.split_panels": true },
      },
    ])("should offer only the shared label for $name", ({ settings }) => {
      const series = createTwoMetricSeries();

      expect(isLeftLabelHidden(series, settings)).toBe(false);
      expect(isRightLabelHidden(series, settings)).toBe(true);
    });

    it("should offer both labels when the chart splits its y-axis", () => {
      const series = createTwoMetricSeries();

      expect(isLeftLabelHidden(series, splitSettings)).toBe(false);
      expect(isRightLabelHidden(series, splitSettings)).toBe(false);
    });

    it("should hide both when y-axis labels are turned off", () => {
      const settings = {
        ...splitSettings,
        "graph.y_axis.labels_enabled": false,
      };
      const series = createTwoMetricSeries();

      expect(isLeftLabelHidden(series, settings)).toBe(true);
      expect(isRightLabelHidden(series, settings)).toBe(true);
    });
  });

  describe("graph.show_trendline", () => {
    const getHidden = checkNotNull(
      GRAPH_TREND_SETTINGS["graph.show_trendline"]?.getHidden,
    );

    it("should be hidden on cards with multiple dimensions", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries(
            { display: "area" },
            {
              data: createMockDatasetData({
                insights: [
                  createMockInsight({ col: "FOO" }),
                  createMockInsight({ col: "BAR" }),
                ],
              }),
            },
          ),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "graph.dimensions": ["FOO", "BAR"],
        },
      );

      expect(isHidden).toBe(true);
    });
  });

  describe("single series trend line customization", () => {
    const CUSTOM_COLOR = "#ED6E6E";

    const seriesWithInsights = (names: string[]) =>
      names.map((name) =>
        createMockSingleSeries(
          { name },
          {
            data: createMockDatasetData({
              insights: [createMockInsight({ col: name })],
            }),
          },
        ),
      );

    const getSettings = (
      seriesSettings: Record<string, SeriesSettings>,
    ): ComputedVisualizationSettings => ({
      "graph.show_trendline": true,
      "graph.dimensions": ["FOO"],
      series_settings: seriesSettings,
      series: (key: LegacySeriesSettingsObjectKey) =>
        seriesSettings[key.card.name ?? ""] ?? {},
    });

    describe("graph.trendline_color", () => {
      const definition = checkNotNull(
        GRAPH_TREND_SETTINGS["graph.trendline_color"],
      );
      const getValue = checkNotNull(definition.getValue);
      const getHidden = checkNotNull(definition.getHidden);
      const getProps = checkNotNull(definition.getProps);

      it("should read the color of the single series", () => {
        const series = seriesWithInsights(["count"]);
        const settings = getSettings({
          count: { "trendline.color": CUSTOM_COLOR },
        });

        expect(getValue(series, settings)).toBe(CUSTOM_COLOR);
      });

      it("should write the color into the single series settings and keep the rest", () => {
        const series = seriesWithInsights(["count"]);
        const settings = getSettings({
          count: { "trendline.style": "dotted" },
          avg: { color: "#88BF4D" },
        });
        const onChangeSettings = jest.fn();
        const { onChange } = getProps(
          series,
          settings,
          _.noop,
          undefined,
          onChangeSettings,
        );

        expect(typeof onChange).toBe("function");
        if (typeof onChange === "function") {
          onChange(CUSTOM_COLOR);
        }

        expect(onChangeSettings).toHaveBeenCalledWith({
          series_settings: {
            count: {
              "trendline.style": "dotted",
              "trendline.color": CUSTOM_COLOR,
            },
            avg: { color: "#88BF4D" },
          },
        });
      });

      it("should be hidden when the trend line is disabled", () => {
        const series = seriesWithInsights(["count"]);

        expect(
          getHidden(series, {
            ...getSettings({}),
            "graph.show_trendline": false,
          }),
        ).toBe(true);
        expect(getHidden(series, getSettings({}))).toBe(false);
      });

      it("should be hidden with multiple series, which are customized per series", () => {
        expect(
          getHidden(seriesWithInsights(["count", "avg"]), getSettings({})),
        ).toBe(true);
      });
    });

    describe("graph.trendline_style", () => {
      const definition = checkNotNull(
        GRAPH_TREND_SETTINGS["graph.trendline_style"],
      );
      const getValue = checkNotNull(definition.getValue);
      const getHidden = checkNotNull(definition.getHidden);
      const getProps = checkNotNull(definition.getProps);

      it("should read the style of the single series", () => {
        const series = seriesWithInsights(["count"]);
        const settings = getSettings({
          count: { "trendline.style": "dashed" },
        });

        expect(getValue(series, settings)).toBe("dashed");
      });

      it("should write the style into the single series settings and keep the rest", () => {
        const series = seriesWithInsights(["count"]);
        const settings = getSettings({
          count: { "trendline.color": CUSTOM_COLOR },
        });
        const onChangeSettings = jest.fn();
        const { onChange } = getProps(
          series,
          settings,
          _.noop,
          undefined,
          onChangeSettings,
        );

        expect(typeof onChange).toBe("function");
        if (typeof onChange === "function") {
          onChange("dotted");
        }

        expect(onChangeSettings).toHaveBeenCalledWith({
          series_settings: {
            count: {
              "trendline.color": CUSTOM_COLOR,
              "trendline.style": "dotted",
            },
          },
        });
      });

      it("should be hidden when the trend line is disabled", () => {
        const series = seriesWithInsights(["count"]);

        expect(
          getHidden(series, {
            ...getSettings({}),
            "graph.show_trendline": false,
          }),
        ).toBe(true);
        expect(getHidden(series, getSettings({}))).toBe(false);
      });

      it("should be hidden with multiple series, which are customized per series", () => {
        expect(
          getHidden(seriesWithInsights(["count", "avg"]), getSettings({})),
        ).toBe(true);
      });
    });
  });
});

describe("GRAPH_DISPLAY_VALUES_SETTINGS", () => {
  describe("graph.label_value_formatting", () => {
    const getDefault = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.label_value_formatting"]?.getDefault,
    );

    it("should default to an adapted value if there are currency styled columns", () => {
      expect(getDefault([], {})).toBe("auto");

      expect(
        getDefault([], {
          column_settings: {
            foo: { currency_style: "code" },
          },
        }),
      ).toBe("auto");

      expect(
        getDefault([], {
          column_settings: {
            foo: { number_style: "currency", currency_style: "symbol" },
          },
        }),
      ).toBe("auto");

      expect(
        getDefault([], {
          column_settings: {
            foo: { number_style: "currency", currency_style: "name" },
          },
        }),
      ).toBe("full");

      expect(
        getDefault([], {
          column_settings: {
            foo: {
              number_style: "currency",
              currency: "AED",
              number_separators: ".",
              decimals: 5,
              scale: 1.235,
              prefix: "$",
              suffix: " units",
            },
          },
        }),
      ).toBe("auto");
    });
  });

  describe("graph.show_values", () => {
    const getHidden = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.show_values"]?.getHidden,
    );

    it("should be hidden on normalized area charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should not be hidden on normalized charts with line series", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "line" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
        },
      );

      expect(isHidden).toBe(false);
    });
  });

  describe("graph.label_value_frequency", () => {
    const getHidden = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.label_value_frequency"]?.getHidden,
    );

    it("should be hidden when data values are hidden", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "line" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "graph.show_values": false,
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden on normalized charts without line series", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden on normalized area charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden on normalized bar charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should not be hidden on normalized charts with line series", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "line" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
          "graph.show_values": true,
        },
      );

      expect(isHidden).toBe(false);
    });
  });

  describe("graph.show_stack_values", () => {
    const getHidden = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.show_stack_values"]?.getHidden,
    );

    it("should be hidden on non-stacked charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": null,
          "graph.show_values": true,
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden on stacked area charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": true,
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should not be hidden on mixed stacked area and bar charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "area" }),
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": true,
        },
      );

      expect(isHidden).toBe(false);
    });

    it("should be hidden on normalized charts bar charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
          "graph.show_values": true,
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden on stacked bar charts when show values setting is false", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": false,
        },
      );

      expect(isHidden).toBe(true);
    });
  });

  describe("graph.stack_value_format", () => {
    const getHidden = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.stack_value_format"]?.getHidden,
    );
    const getDefault = checkNotNull(
      GRAPH_DISPLAY_VALUES_SETTINGS["graph.stack_value_format"]?.getDefault,
    );

    it("should be hidden on non-stacked charts", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": null,
          "graph.show_values": true,
          "graph.show_stack_values": "series",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden when show_values is false", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": false,
          "graph.show_stack_values": "series",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should be hidden when show_stack_values is 'total'", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": true,
          "graph.show_stack_values": "total",
        },
      );

      expect(isHidden).toBe(true);
    });

    it("should not be hidden when conditions are met with 'series'", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": true,
          "graph.show_stack_values": "series",
        },
      );

      expect(isHidden).toBe(false);
    });

    it("should not be hidden when show_stack_values is 'all'", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "stacked",
          "graph.show_values": true,
          "graph.show_stack_values": "all",
        },
      );

      expect(isHidden).toBe(false);
    });

    it("should not be hidden on normalized stacks regardless of show_stack_values", () => {
      const isHidden = getHidden(
        [
          createMockSingleSeries({ display: "bar" }),
          createMockSingleSeries({ display: "bar" }),
        ],
        {
          series: (series) => ({ display: series.card.display }),
          "stackable.stack_type": "normalized",
          "graph.show_values": true,
          "graph.show_stack_values": "total",
        },
      );

      expect(isHidden).toBe(false);
    });

    it("should default to 'value'", () => {
      expect(getDefault([], {})).toBe("value");
    });

    it("should offer Values and Percentages options", () => {
      const getProps = checkNotNull(
        GRAPH_DISPLAY_VALUES_SETTINGS["graph.stack_value_format"]?.getProps,
      );

      expect(getProps([], {}, jest.fn(), {}, jest.fn()).options).toEqual([
        { name: "Values", value: "value" },
        { name: "Percentages", value: "percentage" },
      ]);
    });
  });
});

describe("graph.tooltip_columns", () => {
  const getHidden = checkNotNull(
    TOOLTIP_SETTINGS["graph.tooltip_columns"]?.getHidden,
  );
  const getValue = checkNotNull(
    TOOLTIP_SETTINGS["graph.tooltip_columns"]?.getValue,
  );
  const getProps = checkNotNull(
    TOOLTIP_SETTINGS["graph.tooltip_columns"]?.getProps,
  );

  describe("getHidden", () => {
    it("should be hidden when there are no available additional columns", () => {
      const mockSeries = [
        createMockSingleSeries(
          {},
          {
            data: createMockDatasetData({
              cols: [
                createMockColumn({ name: "dim", base_type: "type/Text" }),
                createMockColumn({ name: "metric", base_type: "type/Number" }),
              ],
            }),
          },
        ),
      ];

      const isHidden = getHidden(mockSeries, {
        "graph.tooltip_type": "series_comparison",
        "graph.dimensions": ["dim"],
        "graph.metrics": ["metric"],
      });

      expect(isHidden).toBe(true);
    });

    it("should not be hidden when there are available additional columns", () => {
      const mockSeries = [
        createMockSingleSeries(
          createMockCard(),
          createMockDataset({
            data: createMockDatasetData({
              cols: [
                createMockColumn({ name: "dim", base_type: "type/Text" }),
                createMockColumn({ name: "metric1", base_type: "type/Number" }),
                createMockColumn({ name: "metric2", base_type: "type/Number" }),
              ],
            }),
          }),
        ),
      ];

      const isHidden = getHidden(mockSeries, {
        "graph.tooltip_type": "series_comparison",
        "graph.dimensions": ["dim"],
        "graph.metrics": ["metric1"],
      });

      expect(isHidden).toBe(false);
    });

    describe("getValue", () => {
      const getMockSeries = (display: VisualizationDisplay) => [
        createMockSingleSeries(
          createMockCard({ display }),
          createMockDataset({
            data: createMockDatasetData({
              cols: [
                createMockColumn({ name: "dim", base_type: "type/Text" }),
                createMockColumn({
                  name: "metric1",
                  base_type: "type/Number",
                }),
                createMockColumn({
                  name: "metric2",
                  base_type: "type/Number",
                }),
                createMockColumn({
                  name: "metric3",
                  base_type: "type/Number",
                }),
                createMockColumn({
                  name: "category",
                  base_type: "type/Text",
                }),
              ],
            }),
          }),
        ),
      ];

      it("should return all available columns on scatter charts by default", () => {
        const value = getValue(getMockSeries("scatter"), {
          "graph.tooltip_type": "series_comparison",
          "graph.dimensions": ["dim"],
          "graph.metrics": ["metric1"],
        });

        expect(value).toStrictEqual([
          '["name","metric2"]',
          '["name","metric3"]',
          '["name","category"]',
        ]);
      });

      it("should return no additional columns by default", () => {
        const value = getValue(getMockSeries("line"), {
          "graph.tooltip_type": "series_comparison",
          "graph.dimensions": ["dim"],
          "graph.metrics": ["metric1"],
        });

        expect(value).toHaveLength(0);
      });

      it("should keep stored columns when stored dimension is missing from raw series (metabase#69790)", () => {
        const value = getValue(getMockSeries("bar"), {
          "graph.dimensions": ["missing_dimension"],
          "graph.metrics": ["metric1"],
          "graph.tooltip_columns": ['["name","category"]'],
        });

        expect(value).toStrictEqual(['["name","category"]']);
      });
    });
  });

  describe("getProps", () => {
    it("should return options for available additional columns", () => {
      const mockSeries = [
        createMockSingleSeries(
          createMockCard(),
          createMockDataset({
            data: createMockDatasetData({
              cols: [
                createMockColumn({ name: "dim", base_type: "type/Text" }),
                createMockColumn({
                  name: "metric1",
                  display_name: "Metric 1",
                  base_type: "type/Number",
                }),
                createMockColumn({
                  name: "metric2",
                  display_name: "Metric 2",
                  base_type: "type/Number",
                }),
              ],
            }),
          }),
        ),
      ];

      const props = getProps(
        mockSeries,
        {
          "graph.dimensions": ["dim"],
          "graph.metrics": ["metric1"],
        },
        jest.fn(),
        undefined,
        jest.fn(),
      );

      expect(props).toMatchObject({
        options: [{ label: "Metric 2", value: '["name","metric2"]' }],
      });
    });
  });
});
