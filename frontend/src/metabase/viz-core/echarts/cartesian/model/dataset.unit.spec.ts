import { createMockSeriesModel } from "__support__/echarts";
import { dayjs } from "metabase/dayjs";
import { parseTimestamp } from "metabase/utils/time-dayjs";
import { checkNumber } from "metabase/utils/types";
import {
  type RowValue,
  type SingleSeries,
  numericScale,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";

import type {
  BreakoutChartColumns,
  CartesianChartColumns,
} from "../../../lib/graph/columns";
import type { ComputedVisualizationSettings } from "../../../types";
import {
  ECHARTS_CATEGORY_AXIS_NULL_VALUE,
  INDEX_KEY,
  POSITIVE_STACK_TOTAL_DATA_KEY,
  X_AXIS_DATA_KEY,
  X_AXIS_RAW_VALUE_DATA_KEY,
} from "../constants/dataset";

import {
  applyVisualizationSettingsDataTransformations,
  getDatasetExtents,
  getDatasetKey,
  getJoinedCardsDataset,
  getNoXAxisValuesErrorMessage,
  getSortedSeriesModels,
  replaceValues,
  sortDataset,
} from "./dataset";
import type {
  ChartDataset,
  LegacySeriesSettingsObjectKey,
  NumericAxisScaleTransforms,
  TimeSeriesXAxisModel,
  XAxisModel,
} from "./types";
import { getBarSeriesDataLabelKey } from "./util";

const createMockComputedVisualizationSettings = (
  opts: Partial<ComputedVisualizationSettings> = {},
) => {
  return createMockVisualizationSettings({
    series: () => ({}),
    ...opts,
  });
};

const yAxisScaleTransforms: NumericAxisScaleTransforms = {
  toEChartsAxisValue: (value: RowValue) => checkNumber(value),
  fromEChartsAxisValue: (value: number) => value,
};

describe("dataset transform functions", () => {
  const xAxisModel: XAxisModel = {
    axisType: "category",
    isHistogram: false,
    valuesCount: 3,
    formatter: (value) => String(value),
  };

  describe("getDatasetKey", () => {
    const column = createMockColumn({ name: "count" });

    it("should return the column name if cardId and breakoutValue are undefined", () => {
      expect(getDatasetKey(column, undefined)).toBe("null:count");
    });

    it("should return the cardId concatenated with column name if cardId is provided and breakoutValue is undefined", () => {
      expect(getDatasetKey(column, 1)).toBe("1:count");
    });

    it("should return the breakoutValue concatenated with column name if breakoutValue is provided and cardId is undefined", () => {
      expect(getDatasetKey(column, undefined, "breakoutValue")).toBe(
        "null:count:breakoutValue",
      );
    });

    it("should return the cardId, breakoutValue and column name concatenated if all are provided", () => {
      expect(getDatasetKey(column, 1, "breakoutValue")).toBe(
        "1:count:breakoutValue",
      );
    });

    it("should handle different types of breakout values correctly", () => {
      expect(getDatasetKey(column, 1, "stringValue")).toBe(
        "1:count:stringValue",
      );
      expect(getDatasetKey(column, 1, 123)).toBe("1:count:123");
      expect(getDatasetKey(column, 1, true)).toBe("1:count:true");
      expect(getDatasetKey(column, 1, null)).toBe("1:count:null");
    });
  });

  describe("getJoinedCardsDataset", () => {
    const columns1: CartesianChartColumns = {
      dimension: { index: 0, column: createMockColumn({ name: "month" }) },
      metrics: [
        {
          index: 2,
          column: createMockColumn({
            name: "count",
            base_type: "type/Integer",
          }),
        },
      ],
    };

    const columns2: BreakoutChartColumns = {
      dimension: { index: 0, column: createMockColumn({ name: "also_month" }) },
      metric: {
        index: 2,
        column: createMockColumn({
          name: "count",
          base_type: "type/Integer",
        }),
      },
      breakout: { index: 1, column: createMockColumn({ name: "type" }) },
    };

    const rawSeries1: SingleSeries = {
      card: createMockCard({ id: 1 }),
      data: createMockDatasetData({
        rows: [
          [1, "category1", 200],
          [2, "category1", 300],
          [3, "category2", 400],
          [3, "category3", 500],
        ],
        cols: [
          columns1.dimension.column,
          createMockColumn({ name: "category" }),
          columns1.metrics[0].column,
        ],
      }),
    };

    const rawSeries2: SingleSeries = {
      card: createMockCard({ id: 2 }),
      data: createMockDatasetData({
        rows: [
          [1, "type1", 100],
          [2, "type1", 200],
          [3, "type2", 300],
          [3, "type3", 400],
        ],
        cols: [
          columns2.dimension.column,
          columns2.breakout.column,
          columns2.metric.column,
        ],
      }),
    };

    it("should sum metrics by the specified dimension", () => {
      const result = getJoinedCardsDataset([rawSeries1], [columns1]);
      expect(result).toStrictEqual([
        {
          [X_AXIS_DATA_KEY]: 1,
          "1:category": "category1",
          "1:month": 1,
          "1:count": 200,
        },
        {
          [X_AXIS_DATA_KEY]: 2,
          "1:category": "category1",
          "1:month": 2,
          "1:count": 300,
        },
        {
          [X_AXIS_DATA_KEY]: 3,
          "1:category": "category2",
          "1:month": 3,
          "1:count": 900,
        },
      ]);
    });

    it("should handle breakout column if provided", () => {
      const result = getJoinedCardsDataset([rawSeries2], [columns2]);
      expect(result).toStrictEqual([
        {
          [X_AXIS_DATA_KEY]: 1,
          "2:also_month:type1": 1,
          "2:count:type1": 100,
          "2:type:type1": "type1",
        },
        {
          [X_AXIS_DATA_KEY]: 2,
          "2:also_month:type1": 2,
          "2:count:type1": 200,
          "2:type:type1": "type1",
        },
        {
          [X_AXIS_DATA_KEY]: 3,
          "2:also_month:type2": 3,
          "2:also_month:type3": 3,
          "2:count:type2": 300,
          "2:count:type3": 400,
          "2:type:type2": "type2",
          "2:type:type3": "type3",
        },
      ]);
    });

    it("should join multiple rawSeries (combined cards) by their dimension columns", () => {
      const result = getJoinedCardsDataset(
        [rawSeries1, rawSeries2],
        [columns1, columns2],
      );
      expect(result).toStrictEqual([
        {
          [X_AXIS_DATA_KEY]: 1,
          "1:category": "category1",
          "1:month": 1,
          "1:count": 200,
          "2:also_month:type1": 1,
          "2:count:type1": 100,
          "2:type:type1": "type1",
        },
        {
          [X_AXIS_DATA_KEY]: 2,
          "1:category": "category1",
          "1:month": 2,
          "1:count": 300,
          "2:also_month:type1": 2,
          "2:count:type1": 200,
          "2:type:type1": "type1",
        },
        {
          [X_AXIS_DATA_KEY]: 3,
          "1:category": "category2",
          "1:month": 3,
          "1:count": 900,
          "2:also_month:type2": 3,
          "2:also_month:type3": 3,
          "2:count:type2": 300,
          "2:count:type3": 400,
          "2:type:type2": "type2",
          "2:type:type3": "type3",
        },
      ]);
    });

    it("should handle empty arrays", () => {
      const result = getJoinedCardsDataset([], []);
      expect(result).toEqual([]);
    });

    it("should use untranslatedRows for breakout dataset keys when present", () => {
      const translatedSeries: SingleSeries = {
        ...rawSeries2,
        data: {
          ...rawSeries2.data,
          rows: [
            [1, "Translated Type1", 100],
            [2, "Translated Type1", 200],
            [3, "Translated Type2", 300],
            [3, "Translated Type3", 400],
          ],
          untranslatedRows: rawSeries2.data.rows,
        },
      };

      const result = getJoinedCardsDataset([translatedSeries], [columns2]);

      expect(result).toStrictEqual([
        {
          [X_AXIS_DATA_KEY]: 1,
          "2:also_month:type1": 1,
          "2:count:type1": 100,
          "2:type:type1": "Translated Type1",
        },
        {
          [X_AXIS_DATA_KEY]: 2,
          "2:also_month:type1": 2,
          "2:count:type1": 200,
          "2:type:type1": "Translated Type1",
        },
        {
          [X_AXIS_DATA_KEY]: 3,
          "2:also_month:type2": 3,
          "2:also_month:type3": 3,
          "2:count:type2": 300,
          "2:count:type3": 400,
          "2:type:type2": "Translated Type2",
          "2:type:type3": "Translated Type3",
        },
      ]);
    });
  });

  describe("replaceValues", () => {
    it("should replace missing values with zeros according to the replacer function", () => {
      const dataset: ChartDataset = [
        { [X_AXIS_DATA_KEY]: 1, key1: null, key2: 2 },
        { [X_AXIS_DATA_KEY]: 2, key1: 3, key2: null },
      ];
      const replacer = (dataKey: string, value: RowValue) => {
        if (dataKey === "key1") {
          return value;
        }
        return value ?? 0;
      };

      const result = replaceValues(dataset, replacer);

      expect(result).toEqual([
        { [X_AXIS_DATA_KEY]: 1, key1: null, key2: 2 },
        { [X_AXIS_DATA_KEY]: 2, key1: 3, key2: 0 },
      ]);
    });
  });

  describe("applyVisualizationSettingsDataTransformations", () => {
    const originalDataset = [
      {
        [X_AXIS_DATA_KEY]: "A",
        dimensionKey: "A",
        series1: 100,
        series2: 200,
        unusedSeries: 100,
      },
      {
        [X_AXIS_DATA_KEY]: "B",
        dimensionKey: "B",
        series1: 300,
        series2: 400,
        unusedSeries: 100,
      },
    ];

    const seriesModels = [
      createMockSeriesModel({ dataKey: "series1" }),
      createMockSeriesModel({ dataKey: "series2" }),
    ];

    it("should populate dataset with min numeric values for positive and negative stack totals", () => {
      const result = applyVisualizationSettingsDataTransformations(
        originalDataset,
        [
          {
            seriesKeys: seriesModels.map((seriesModel) => seriesModel.dataKey),
            display: "bar",
            axis: "left",
          },
        ],
        xAxisModel,
        seriesModels,
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          "stackable.stack_type": "stacked",
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          [POSITIVE_STACK_TOTAL_DATA_KEY]: Number.MIN_VALUE,
          dimensionKey: "A",
          series1: 100,
          series2: 200,
          unusedSeries: 100,
        },
        {
          [INDEX_KEY]: 1,
          [X_AXIS_DATA_KEY]: "B",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "B",
          [POSITIVE_STACK_TOTAL_DATA_KEY]: Number.MIN_VALUE,
          dimensionKey: "B",
          series1: 300,
          series2: 400,
          unusedSeries: 100,
        },
      ]);
    });

    // https://github.com/metabase/metabase/issues/90891
    it("should normalize stacks with negative values by the sum of the absolute values", () => {
      const dataset = [
        { [X_AXIS_DATA_KEY]: "Mixed", series1: 50, series2: 50, series3: -30 },
        {
          [X_AXIS_DATA_KEY]: "Mostly negative",
          series1: 10,
          series2: 50,
          series3: -100,
        },
        {
          [X_AXIS_DATA_KEY]: "Sums to zero",
          series1: 50,
          series2: 50,
          series3: -100,
        },
      ];
      const stackSeriesModels = ["series1", "series2", "series3"].map(
        (dataKey) => createMockSeriesModel({ dataKey }),
      );

      const result = applyVisualizationSettingsDataTransformations(
        dataset,
        [
          {
            seriesKeys: ["series1", "series2", "series3"],
            display: "bar",
            axis: "left",
          },
        ],
        xAxisModel,
        stackSeriesModels,
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          "stackable.stack_type": "normalized",
        }),
      );

      expect(result).toMatchObject([
        { series1: 50 / 130, series2: 50 / 130, series3: -30 / 130 },
        { series1: 10 / 160, series2: 50 / 160, series3: -100 / 160 },
        { series1: 50 / 200, series2: 50 / 200, series3: -100 / 200 },
      ]);
    });

    it("should not use line series to create stacked bar total labels (UXW-3433)", () => {
      const dataset = [
        {
          [X_AXIS_DATA_KEY]: "A",
          dimensionKey: "A",
          barSeries: null,
          lineSeries: 100,
        },
        {
          [X_AXIS_DATA_KEY]: "B",
          dimensionKey: "B",
          barSeries: 200,
          lineSeries: 300,
        },
      ];
      const barSeriesModel = createMockSeriesModel({ dataKey: "barSeries" });
      const lineSeriesModel = createMockSeriesModel({ dataKey: "lineSeries" });

      const result = applyVisualizationSettingsDataTransformations(
        dataset,
        [{ seriesKeys: ["barSeries"], display: "bar", axis: "left" }],
        xAxisModel,
        [barSeriesModel, lineSeriesModel],
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          "stackable.stack_type": "stacked",
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          dimensionKey: "A",
          barSeries: null,
          lineSeries: 100,
        },
        {
          [INDEX_KEY]: 1,
          [X_AXIS_DATA_KEY]: "B",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "B",
          [POSITIVE_STACK_TOTAL_DATA_KEY]: Number.MIN_VALUE,
          dimensionKey: "B",
          barSeries: 200,
          lineSeries: 300,
        },
      ]);
    });

    it("should return an array of normalized datasets", () => {
      const result = applyVisualizationSettingsDataTransformations(
        originalDataset,
        [
          {
            seriesKeys: seriesModels.map((seriesModel) => seriesModel.dataKey),
            display: "bar",
            axis: "left",
          },
        ],
        xAxisModel,
        seriesModels,
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          "stackable.stack_type": "normalized",
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          dimensionKey: "A",
          series1: 1 / 3,
          series2: 2 / 3,
          unusedSeries: 100,
        },
        {
          [INDEX_KEY]: 1,
          [X_AXIS_DATA_KEY]: "B",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "B",
          dimensionKey: "B",
          series1: 3 / 7,
          series2: 4 / 7,
          unusedSeries: 100,
        },
      ]);
    });

    it("should handle rows with missing values", () => {
      const dataset = [
        {
          [X_AXIS_DATA_KEY]: "A",
          dimensionKey: "A",
          series1: null,
          series2: 200,
        },
      ];

      const result = applyVisualizationSettingsDataTransformations(
        dataset,
        [],
        xAxisModel,
        seriesModels,
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          series: (key: LegacySeriesSettingsObjectKey) => ({
            "line.missing":
              key.card._seriesKey === "series1" ? "zero" : undefined,
          }),
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          dimensionKey: "A",
          series1: 0,
          series2: 200,
        },
      ]);
    });

    it("should replace bar series zero values with nulls when the series has non-zero values", () => {
      const dataset = [
        {
          [X_AXIS_DATA_KEY]: "A",
          series1: 0,
        },
        {
          [X_AXIS_DATA_KEY]: "B",
          series1: 10,
        },
      ];

      const result = applyVisualizationSettingsDataTransformations(
        dataset,
        [],
        xAxisModel,
        [createMockSeriesModel({ dataKey: "series1" })],
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          series: () => ({ display: "bar" }),
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          [getBarSeriesDataLabelKey("series1", "+")]: Number.MIN_VALUE,
          series1: null,
        },
        {
          [INDEX_KEY]: 1,
          [X_AXIS_DATA_KEY]: "B",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "B",
          [getBarSeriesDataLabelKey("series1", "+")]: Number.MIN_VALUE,
          series1: 10,
        },
      ]);
    });

    it("should preserve bar series zero values when the whole series is zero", () => {
      const dataset = [
        {
          [X_AXIS_DATA_KEY]: "A",
          series1: 0,
        },
        {
          [X_AXIS_DATA_KEY]: "B",
          series1: 0,
        },
      ];

      const result = applyVisualizationSettingsDataTransformations(
        dataset,
        [],
        xAxisModel,
        [createMockSeriesModel({ dataKey: "series1" })],
        [],
        yAxisScaleTransforms,
        createMockComputedVisualizationSettings({
          series: () => ({ display: "bar" }),
        }),
      );

      expect(result).toEqual([
        {
          [INDEX_KEY]: 0,
          [X_AXIS_DATA_KEY]: "A",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "A",
          [getBarSeriesDataLabelKey("series1", "+")]: Number.MIN_VALUE,
          series1: 0,
        },
        {
          [INDEX_KEY]: 1,
          [X_AXIS_DATA_KEY]: "B",
          [X_AXIS_RAW_VALUE_DATA_KEY]: "B",
          [getBarSeriesDataLabelKey("series1", "+")]: Number.MIN_VALUE,
          series1: 0,
        },
      ]);
    });

    describe("ordinal series", () => {
      it("should stringify x values if they're objects (metabase#52684)", () => {
        // Unjustified type cast. FIXME
        const dataset = [
          {
            [X_AXIS_DATA_KEY]: null,
            "null:key5": null,
            "null:count": 2,
          },
          {
            [X_AXIS_DATA_KEY]: {
              nestedKey1: "nestedValue13",
            },
            "null:key5": {
              nestedKey1: "nestedValue13",
            },
            "null:count": 1,
          },
          {
            [X_AXIS_DATA_KEY]: {
              nestedKey1: "nestedValue2",
            },
            "null:key5": {
              nestedKey1: "nestedValue2",
            },
            "null:count": 1,
          },
          {
            [X_AXIS_DATA_KEY]: {
              nestedKey1: "nestedValue7",
              nestedKey2: "nestedValue8",
            },
            "null:key5": {
              nestedKey1: "nestedValue7",
              nestedKey2: "nestedValue8",
            },
            "null:count": 1,
          },
          // `dataset` is not valid per se, but we want to test the transformation logic
          // and this value was taken from a real dataset causing a real bug so ¯\_(ツ)_/¯
        ] as any;

        const result = applyVisualizationSettingsDataTransformations(
          dataset,
          [],
          xAxisModel,
          [createMockSeriesModel({ dataKey: "series1" })],
          [],
          yAxisScaleTransforms,
          createMockComputedVisualizationSettings(),
        );

        expect(result).toEqual([
          {
            [INDEX_KEY]: 0,
            [X_AXIS_DATA_KEY]: ECHARTS_CATEGORY_AXIS_NULL_VALUE,
            [X_AXIS_RAW_VALUE_DATA_KEY]: ECHARTS_CATEGORY_AXIS_NULL_VALUE,
            "null:count": 2,
            "null:key5": null,
          },
          {
            [INDEX_KEY]: 1,
            [X_AXIS_DATA_KEY]: '{"nestedKey1":"nestedValue13"}',
            [X_AXIS_RAW_VALUE_DATA_KEY]: {
              nestedKey1: "nestedValue13",
            },
            "null:count": 1,
            "null:key5": {
              nestedKey1: "nestedValue13",
            },
          },
          {
            [INDEX_KEY]: 2,
            [X_AXIS_DATA_KEY]: '{"nestedKey1":"nestedValue2"}',
            [X_AXIS_RAW_VALUE_DATA_KEY]: {
              nestedKey1: "nestedValue2",
            },
            "null:count": 1,
            "null:key5": {
              nestedKey1: "nestedValue2",
            },
          },
          {
            [INDEX_KEY]: 3,
            [X_AXIS_DATA_KEY]:
              '{"nestedKey1":"nestedValue7","nestedKey2":"nestedValue8"}',
            [X_AXIS_RAW_VALUE_DATA_KEY]: {
              nestedKey1: "nestedValue7",
              nestedKey2: "nestedValue8",
            },
            "null:count": 1,
            "null:key5": {
              nestedKey1: "nestedValue7",
              nestedKey2: "nestedValue8",
            },
          },
        ]);
      });
    });

    describe("time series", () => {
      const dataset = [
        {
          [X_AXIS_DATA_KEY]: "2020-01-01T00:00:00.000Z",
          dimensionKey: "A",
          series1: 10,
        },
        // Missing February
        {
          [X_AXIS_DATA_KEY]: "2020-03-01T00:00:00.000Z",
          dimensionKey: "A",
          series1: 20,
        },
      ];

      const xAxisModel: TimeSeriesXAxisModel = {
        axisType: "time",
        intervalsCount: 2,
        interval: {
          count: 1,
          unit: "month",
        },
        timezone: "UTC",
        range: [dayjs(), dayjs()],
        formatter: (value) => String(value),
        fromEChartsAxisValue: () => dayjs(),
        toEChartsAxisValue: (val) => String(val),
      };

      it("should replace missing values with zeros based on the x-axis interval", () => {
        const result = applyVisualizationSettingsDataTransformations(
          dataset,
          [],
          xAxisModel,
          [createMockSeriesModel({ dataKey: "series1" })],
          [],
          yAxisScaleTransforms,
          createMockComputedVisualizationSettings({
            series: () => ({
              "line.missing": "zero",
            }),
          }),
        );

        expect(result).toEqual([
          {
            [INDEX_KEY]: 0,
            [X_AXIS_DATA_KEY]: "2020-01-01T00:00:00.000Z",
            [X_AXIS_RAW_VALUE_DATA_KEY]: "2020-01-01T00:00:00.000Z",
            dimensionKey: "A",
            series1: 10,
          },
          {
            [X_AXIS_DATA_KEY]: "2020-02-01T00:00:00.000Z",
            [X_AXIS_RAW_VALUE_DATA_KEY]: "2020-02-01T00:00:00.000Z",
            series1: 0,
          },
          {
            [INDEX_KEY]: 1,
            [X_AXIS_DATA_KEY]: "2020-03-01T00:00:00.000Z",
            [X_AXIS_RAW_VALUE_DATA_KEY]: "2020-03-01T00:00:00.000Z",
            dimensionKey: "A",
            series1: 20,
          },
        ]);
      });

      it("should not replace missing values with zeros when x-axis interval is too big", () => {
        const result = applyVisualizationSettingsDataTransformations(
          dataset,
          [],
          { ...xAxisModel, intervalsCount: 10001 },
          [createMockSeriesModel({ dataKey: "series1" })],
          [],
          yAxisScaleTransforms,
          createMockComputedVisualizationSettings({
            series: () => ({
              "line.missing": "zero",
            }),
          }),
        );

        expect(result).toHaveLength(dataset.length);
      });

      it("should replace the missing DST spring-forward week with zero (#71811)", () => {
        const dstDataset = [
          {
            [X_AXIS_DATA_KEY]: "2026-03-01T00:00:00-05:00",
            series1: 12,
          },
          {
            [X_AXIS_DATA_KEY]: "2026-03-15T00:00:00-04:00",
            series1: 10,
          },
        ];
        const dstXAxisModel: TimeSeriesXAxisModel = {
          ...xAxisModel,
          intervalsCount: 2,
          interval: {
            count: 1,
            unit: "week",
          },
          timezone: "America/New_York",
          toEChartsAxisValue: (value) => {
            return parseTimestamp(value)
              .tz("America/New_York")
              .format("YYYY-MM-DDTHH:mm:ss[Z]");
          },
        };

        const result = applyVisualizationSettingsDataTransformations(
          dstDataset,
          [],
          dstXAxisModel,
          [createMockSeriesModel({ dataKey: "series1" })],
          [],
          yAxisScaleTransforms,
          createMockComputedVisualizationSettings({
            series: () => ({
              "line.missing": "zero",
            }),
          }),
        );

        expect(result.map((datum) => datum[X_AXIS_DATA_KEY])).toEqual([
          "2026-03-01T00:00:00Z",
          "2026-03-08T00:00:00Z",
          "2026-03-15T00:00:00Z",
        ]);
        expect(result.map((datum) => datum.series1)).toEqual([12, 0, 10]);
      });
    });

    describe("null dimension values", () => {
      const validDatum = {
        [X_AXIS_DATA_KEY]: dayjs().toISOString(),
        count: 110,
        created_at: dayjs().toISOString(),
      };

      const nullishDatum = {
        [X_AXIS_DATA_KEY]: null,
        count: 250,
        created_at: null,
      };

      const xAxisModel: XAxisModel = {
        axisType: "time",
        intervalsCount: 0,
        interval: { unit: "year", count: 100 },
        timezone: "UTC",
        range: [dayjs(), dayjs()],
        formatter: (value) => String(value),
        fromEChartsAxisValue: () => dayjs(),
        toEChartsAxisValue: (val) => String(val),
      };

      const seriesModels = [createMockSeriesModel({ dataKey: "count" })];

      it("should filter out null dimension values", () => {
        const dataset = [validDatum, nullishDatum];

        const result = applyVisualizationSettingsDataTransformations(
          dataset,
          [],
          xAxisModel,
          seriesModels,
          [],
          yAxisScaleTransforms,
          createMockComputedVisualizationSettings(),
        );

        expect(result).toEqual([
          {
            ...validDatum,
            [INDEX_KEY]: 0,
            [X_AXIS_RAW_VALUE_DATA_KEY]: validDatum[X_AXIS_DATA_KEY],
          },
        ]);
      });

      it("should throw an error if dataset ends up empty after filtering null dimension values", () => {
        expect(() =>
          applyVisualizationSettingsDataTransformations(
            [nullishDatum],
            [],
            xAxisModel,
            seriesModels,
            [],
            yAxisScaleTransforms,
            createMockComputedVisualizationSettings(),
          ),
        ).toThrow(getNoXAxisValuesErrorMessage());
      });
    });

    it("should work on empty datasets", () => {
      const result = applyVisualizationSettingsDataTransformations(
        [],
        [],
        xAxisModel,
        seriesModels,
        [],
        yAxisScaleTransforms,
        createMockVisualizationSettings({
          series: (key: LegacySeriesSettingsObjectKey) => ({
            "line.missing":
              key.card._seriesKey === "series1" ? "zero" : undefined,
          }),
          "stackable.stack_type": "stacked",
        }),
      );

      expect(result).toEqual([]);
    });
  });

  describe("getDatasetExtents", () => {
    const keys = ["series1", "series2"];

    test("should return correct extents for each series", () => {
      const dataset = [
        { [X_AXIS_DATA_KEY]: 1, series1: -100, series2: 4 },
        { [X_AXIS_DATA_KEY]: 2, series1: 3, series2: 2 },
        { [X_AXIS_DATA_KEY]: 3, series1: 2, series2: 5 },
      ];

      const result = getDatasetExtents(keys, dataset);

      expect(result).toEqual({
        series1: [-100, 3],
        series2: [2, 5],
      });
    });

    test("should ignore non-numeric values", () => {
      const keys = ["series1", "series2"];
      const dataset = [
        { [X_AXIS_DATA_KEY]: 1, series1: 1, series2: null },
        { [X_AXIS_DATA_KEY]: 2, series1: null, series2: 2 },
        { [X_AXIS_DATA_KEY]: 3, series1: 2, series2: null },
      ];

      const result = getDatasetExtents(keys, dataset);

      expect(result).toEqual({
        series1: [1, 2],
        series2: [2, 2],
      });
    });
  });

  describe("sortDataset", () => {
    const seriesKey = "value";

    it("should sort time-series datasets", () => {
      const dataset = [
        { [X_AXIS_DATA_KEY]: "2022-03-01", [seriesKey]: 10 },
        { [X_AXIS_DATA_KEY]: "2022-01-01", [seriesKey]: 5 },
        { [X_AXIS_DATA_KEY]: "2022-02-01", [seriesKey]: 8 },
      ];

      const result = sortDataset(dataset, "timeseries");

      expect(result[0][X_AXIS_DATA_KEY]).toBe("2022-01-01");
      expect(result[1][X_AXIS_DATA_KEY]).toBe("2022-02-01");
      expect(result[2][X_AXIS_DATA_KEY]).toBe("2022-03-01");
    });

    it("should sort valid dates and move null dates to the end", () => {
      const dataset = [
        { [X_AXIS_DATA_KEY]: "2022-03-01", [seriesKey]: 10 },
        { [X_AXIS_DATA_KEY]: null, [seriesKey]: 2 },
        { [X_AXIS_DATA_KEY]: "2022-01-01", [seriesKey]: 5 },
        { [X_AXIS_DATA_KEY]: "2022-02-01", [seriesKey]: 8 },
      ];

      const result = sortDataset(dataset, "timeseries");

      expect(result.map((datum) => datum[X_AXIS_DATA_KEY])).toEqual([
        "2022-01-01",
        "2022-02-01",
        "2022-03-01",
        null,
      ]);
    });

    it.each(numericScale)("should sort numeric datasets", (xAxisScale) => {
      const dataset = [
        { [X_AXIS_DATA_KEY]: 1000, [seriesKey]: 10 },
        { [X_AXIS_DATA_KEY]: 1, [seriesKey]: 5 },
        { [X_AXIS_DATA_KEY]: 5, [seriesKey]: 8 },
      ];

      const result = sortDataset(dataset, xAxisScale);

      expect(result[0][X_AXIS_DATA_KEY]).toBe(1);
      expect(result[1][X_AXIS_DATA_KEY]).toBe(5);
      expect(result[2][X_AXIS_DATA_KEY]).toBe(1000);
    });
  });

  describe("getSortedSeriesModels", () => {
    const KEYS = ["A", "B", "C"];
    const seriesModels = KEYS.map((key) =>
      createMockSeriesModel({ dataKey: key }),
    );
    const settings = createMockComputedVisualizationSettings({
      "graph.series_order": KEYS.map((key) => ({
        key,
        name: key,
        enabled: true,
      })),
      "stackable.stack_type": "stacked",
    });
    const getSortedKeys = (isRowChart?: boolean) =>
      getSortedSeriesModels(seriesModels, settings, isRowChart).map(
        (seriesModel) => seriesModel.dataKey,
      );

    it("reverses stacked series so the stack matches the sidebar order", () => {
      expect(getSortedKeys()).toEqual(["C", "B", "A"]);
    });

    it("keeps row chart stacks in sidebar order, since they grow left to right", () => {
      expect(getSortedKeys(true)).toEqual(["A", "B", "C"]);
    });
  });
});
