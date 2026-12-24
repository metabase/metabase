import {
  createMockBreakoutSeriesModel,
  createMockCartesianChartModel,
  createMockSeriesModel,
} from "__support__/echarts";
import { dayjs } from "metabase/dayjs";
import {
  type AxisFormatter,
  type ComputedVisualizationSettings,
  type Datum,
  type DimensionModel,
  type EChartsSeriesBrushEndEvent,
  type EChartsSeriesBrushSelectedEvent,
  type EChartsSeriesMouseEvent,
  type EChartsTooltipModel,
  INDEX_KEY,
  ROW_CHART_MIN_BAR_HEIGHT,
  X_AXIS_DATA_KEY,
  foldRowChartModel,
  getDatasetKey,
} from "metabase/viz-core";
import type { DatasetColumn } from "metabase-types/api";
import {
  createMockColumn,
  createMockDatetimeColumn,
  createMockSingleSeries,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";

import {
  canBrush,
  getAdjustedBrushEndEvent,
  getBrushClickObject,
  getEventDimensions,
  getGoalFormatter,
  getGoalLineHoverData,
  getSeriesClickData,
  getSeriesHovered,
  getTooltipModel,
  normalizeDimensionValue,
} from "./events";

const CARD_ID = 107;

const createdAtColumn = createMockDatetimeColumn({
  name: "CREATED_AT",
  display_name: "Created At: Month",
  source: "breakout",
  semantic_type: "type/CreationTimestamp",
});

const sourceColumn = createMockColumn({
  name: "SOURCE",
  display_name: "User → Source",
  source: "breakout",
  base_type: "type/Text",
  effective_type: "type/Text",
  semantic_type: "type/Source",
});

const sumColumn = createMockColumn({
  name: "sum",
  display_name: "Sum of Total",
  source: "aggregation",
  base_type: "type/Float",
  effective_type: "type/Float",
});

const dimensionModel: DimensionModel = {
  column: createdAtColumn,
  columnIndex: 0,
  columnByCardId: { [CARD_ID]: createdAtColumn },
  columns: [createdAtColumn],
};

describe("getEventDimensions", () => {
  // Reproduces issue #73803: a scatterplot with two breakouts (a temporal X-axis and a categorical
  // breakout) must surface ALL breakout dimensions on the click context, even when the categorical
  // breakout isn't bound to series/color in viz settings. Previously only the X-axis dimension was
  // included, so "See these records" dropped the categorical filter from the drill-thru query. (#73803)
  it("includes all breakout columns when a scatterplot's categorical breakout is not bound to series/color (#73803)", () => {
    const createdAtKey = `${CARD_ID}:CREATED_AT`;
    const sourceKey = `${CARD_ID}:SOURCE`;
    const sumKey = `${CARD_ID}:sum`;

    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "2027-10-01T00:00:00Z",
      [createdAtKey]: "2027-10-01T00:00:00Z",
      [sourceKey]: "Affiliate",
      [sumKey]: 6720.6432478784345,
    };

    const chartModel = createMockCartesianChartModel({
      columnByDataKey: {
        [createdAtKey]: createdAtColumn,
        [sourceKey]: sourceColumn,
        [sumKey]: sumColumn,
      },
    });

    // Scatter series model without `breakoutColumn`: this is what happens when graph.dimensions
    // has only the X-axis column even though the underlying query has a second breakout.
    const seriesModel = createMockSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      columnIndex: 2,
      cardId: CARD_ID,
      vizSettingsKey: "sum",
    });

    const dimensions = getEventDimensions(
      chartModel,
      datum,
      dimensionModel,
      seriesModel,
    );

    expect(dimensions).toEqual([
      { column: createdAtColumn, value: "2027-10-01T00:00:00" },
      { column: sourceColumn, value: "Affiliate" },
    ]);
  });

  // The same field can be broken out twice with different temporal units (e.g. CREATED_AT bucketed
  // by month AND year). The result columns are deduplicated to "CREATED_AT" and "CREATED_AT_2",
  // each becoming a separate DatasetColumn — so both should land in dimensions, even though they
  // point at the same underlying field.
  it("includes both breakouts when the same field is broken out twice with different temporal units", () => {
    const monthColumn = createMockDatetimeColumn({
      name: "CREATED_AT",
      display_name: "Created At: Month",
      source: "breakout",
      semantic_type: "type/CreationTimestamp",
      unit: "month",
    });

    const yearColumn = createMockDatetimeColumn({
      name: "CREATED_AT_2",
      display_name: "Created At: Year",
      source: "breakout",
      semantic_type: "type/CreationTimestamp",
      unit: "year",
    });

    const monthKey = `${CARD_ID}:CREATED_AT`;
    const yearKey = `${CARD_ID}:CREATED_AT_2`;
    const sumKey = `${CARD_ID}:sum`;

    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "2027-10-01T00:00:00Z",
      [monthKey]: "2027-10-01T00:00:00Z",
      [yearKey]: "2027-01-01T00:00:00Z",
      [sumKey]: 6720.6432478784345,
    };

    const chartModel = createMockCartesianChartModel({
      columnByDataKey: {
        [monthKey]: monthColumn,
        [yearKey]: yearColumn,
        [sumKey]: sumColumn,
      },
    });

    const dimensionModelMonthAxis: DimensionModel = {
      column: monthColumn,
      columnIndex: 0,
      columnByCardId: { [CARD_ID]: monthColumn },
      columns: [monthColumn],
    };

    const seriesModel = createMockSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      columnIndex: 2,
      cardId: CARD_ID,
      vizSettingsKey: "sum",
    });

    const dimensions = getEventDimensions(
      chartModel,
      datum,
      dimensionModelMonthAxis,
      seriesModel,
    );

    expect(dimensions).toEqual([
      { column: monthColumn, value: "2027-10-01T00:00:00" },
      { column: yearColumn, value: "2027-01-01T00:00:00Z" },
    ]);
  });

  it("does not duplicate the breakout column already provided by seriesModel.breakoutColumn", () => {
    const createdAtKey = `${CARD_ID}:CREATED_AT:Affiliate`;
    const sourceKey = `${CARD_ID}:SOURCE:Affiliate`;
    const sumKey = `${CARD_ID}:sum:Affiliate`;

    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "2027-10-01T00:00:00Z",
      [createdAtKey]: "2027-10-01T00:00:00Z",
      [sourceKey]: "Affiliate",
      [sumKey]: 6720.6432478784345,
    };

    const chartModel = createMockCartesianChartModel({
      columnByDataKey: {
        [createdAtKey]: createdAtColumn,
        [sourceKey]: sourceColumn,
        [sumKey]: sumColumn,
      },
    });

    // Series model WITH breakoutColumn (the working case where series/color is set).
    const seriesModel = createMockBreakoutSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      columnIndex: 2,
      cardId: CARD_ID,
      vizSettingsKey: "Affiliate",
      breakoutColumn: sourceColumn,
      breakoutColumnIndex: 1,
      breakoutValue: "Affiliate",
    });

    const dimensions = getEventDimensions(
      chartModel,
      datum,
      dimensionModel,
      seriesModel,
    );

    expect(dimensions).toEqual([
      { column: createdAtColumn, value: "2027-10-01T00:00:00" },
      { column: sourceColumn, value: "Affiliate" },
    ]);
  });
});

describe("getSeriesClickData", () => {
  const categoryColumn = createMockColumn({
    name: "CATEGORY",
    display_name: "Category",
    source: "breakout",
  });

  const sumColumn = createMockColumn({
    name: "sum",
    display_name: "Sum",
    source: "aggregation",
  });

  const dataKey = getDatasetKey(sumColumn, CARD_ID);

  it("supplies cardId, metric column, dimensions, and normalized dates", () => {
    const createdAtColumn = createMockDatetimeColumn({
      name: "CREATED_AT",
      source: "breakout",
    });
    const createdAtKey = getDatasetKey(createdAtColumn, CARD_ID);
    const sumKey = dataKey;
    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "2027-10-01T00:00:00Z",
      [createdAtKey]: "2027-10-01T00:00:00Z",
      [sumKey]: 42,
    };

    const seriesModel = createMockSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      columnIndex: 1,
      cardId: CARD_ID,
    });

    const chartModel = createMockCartesianChartModel({
      seriesModels: [seriesModel],
      seriesIdToDataKey: { [sumKey]: sumKey },
      dataset: [datum],
      // Unjustified type cast. FIXME
      transformedDataset: [
        { [X_AXIS_DATA_KEY]: "", [INDEX_KEY]: 0 },
      ] as Datum[],
      columnByDataKey: {
        [createdAtKey]: createdAtColumn,
        [sumKey]: sumColumn,
      },
      dimensionModel: {
        column: createdAtColumn,
        columnIndex: 0,
        columnByCardId: { [CARD_ID]: createdAtColumn },
        columns: [createdAtColumn],
      },
      cardsColumns: [
        {
          dimension: { column: createdAtColumn, index: 0 },
          metrics: [{ column: sumColumn, index: 1 }],
        },
      ],
    });

    const clickData = getSeriesClickData(
      chartModel,
      {},
      // Unjustified type cast. FIXME
      {
        seriesId: sumKey,
        dataIndex: 0,
        event: { event: new MouseEvent("click") },
      } as EChartsSeriesMouseEvent,
    );

    expect(clickData).toMatchObject({
      cardId: CARD_ID,
      column: sumColumn,
      value: 42,
      dimensions: [
        {
          column: createdAtColumn,
          value: normalizeDimensionValue(
            createdAtColumn,
            "2027-10-01T00:00:00Z",
          ),
        },
      ],
    });
  });

  it("includes breakout dimensions alongside the x-axis dimension", () => {
    const sourceColumn = createMockColumn({
      name: "SOURCE",
      source: "breakout",
    });
    const sourceKey = getDatasetKey(sourceColumn, CARD_ID);
    const categoryKey = getDatasetKey(categoryColumn, CARD_ID);
    const sumKey = dataKey;
    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "Gadget",
      [categoryKey]: "Gadget",
      [sourceKey]: "Affiliate",
      [sumKey]: 12,
    };

    const seriesModel = createMockBreakoutSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      cardId: CARD_ID,
      breakoutColumn: sourceColumn,
      breakoutValue: "Affiliate",
    });

    const chartModel = createMockCartesianChartModel({
      seriesModels: [seriesModel],
      seriesIdToDataKey: { [sumKey]: sumKey },
      dataset: [datum],
      // Unjustified type cast. FIXME
      transformedDataset: [
        { [X_AXIS_DATA_KEY]: "", [INDEX_KEY]: 0 },
      ] as Datum[],
      columnByDataKey: {
        [categoryKey]: categoryColumn,
        [sourceKey]: sourceColumn,
        [sumKey]: sumColumn,
      },
      dimensionModel: {
        column: categoryColumn,
        columnIndex: 0,
        columnByCardId: { [CARD_ID]: categoryColumn },
        columns: [categoryColumn],
      },
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          breakout: { column: sourceColumn, index: 1 },
          metric: { column: sumColumn, index: 2 },
        },
      ],
    });

    const clickData = getSeriesClickData(
      chartModel,
      {},
      // Unjustified type cast. FIXME
      {
        seriesId: sumKey,
        dataIndex: 0,
        event: { event: new MouseEvent("click") },
      } as EChartsSeriesMouseEvent,
    );

    expect(clickData?.dimensions).toEqual([
      { column: categoryColumn, value: "Gadget" },
      { column: sourceColumn, value: "Affiliate" },
    ]);
  });
});

describe("canBrush", () => {
  const productIdColumn = createMockColumn({
    name: "PRODUCT_ID",
    display_name: "Product ID",
    source: "breakout",
    base_type: "type/Integer",
    effective_type: "type/Integer",
  });

  const sumSubtotalColumn = createMockColumn({
    name: "sum",
    display_name: "Sum of Subtotal",
    source: "aggregation",
    base_type: "type/Float",
    effective_type: "type/Float",
  });

  const sumTotalColumn = createMockColumn({
    name: "sum_2",
    display_name: "Sum of Total",
    source: "aggregation",
    base_type: "type/Float",
    effective_type: "type/Float",
  });

  const binnedQuantityColumn = createMockColumn({
    name: "QUANTITY",
    display_name: "Quantity: 10 bins",
    source: "breakout",
    base_type: "type/Integer",
    effective_type: "type/Integer",
    binning_info: {
      binning_strategy: "num-bins",
      bin_width: 10,
    },
  });

  const baseSettings: ComputedVisualizationSettings = {
    "graph.x_axis.scale": "linear",
  };

  const onChangeCardAndRun = jest.fn();

  // Reproduces UXW-3333 (metabase#71073): a scatter chart with aggregations on
  // both axes ends up with `dimensionModel.column.source === "aggregation"`.
  // The brush-to-filter handler can't safely filter an aggregation in the same
  // stage that produces it (the resulting MBQL is rejected by the QP), so brush
  // must be disabled in this configuration.
  it("returns false when the x-axis dimension is an aggregation column (metabase#71073)", () => {
    const series = [
      createMockSingleSeries(
        {},
        {
          data: { cols: [sumSubtotalColumn, sumTotalColumn, productIdColumn] },
        },
      ),
    ];

    expect(
      canBrush(series, baseSettings, sumSubtotalColumn, onChangeCardAndRun),
    ).toBe(false);
  });

  it("returns true when the x-axis dimension is a breakout column", () => {
    const series = [
      createMockSingleSeries(
        {},
        { data: { cols: [productIdColumn, sumSubtotalColumn] } },
      ),
    ];

    expect(
      canBrush(series, baseSettings, productIdColumn, onChangeCardAndRun),
    ).toBe(true);
  });

  it.each([
    { name: "a saved product analysis", id: 1 },
    { name: "an unsaved product analysis", id: undefined },
  ])("returns false for $name", ({ id }) => {
    const series = [
      createMockSingleSeries(
        { id, type: "product-analysis" },
        { data: { cols: [productIdColumn, sumSubtotalColumn] } },
      ),
    ];

    expect(
      canBrush(series, baseSettings, productIdColumn, onChangeCardAndRun),
    ).toBe(false);
  });

  // External `onBrush` consumers (e.g. MetricsViewer) handle the range
  // themselves and never produce an aggregation-on-aggregation filter, so brush
  // should remain enabled even when the x-axis dimension is an aggregation.
  it("returns true for external onBrush even when the x-axis is an aggregation", () => {
    const series = [
      createMockSingleSeries(
        {},
        {
          data: { cols: [sumSubtotalColumn, sumTotalColumn, productIdColumn] },
        },
      ),
    ];
    const onBrush = jest.fn();

    expect(
      canBrush(series, baseSettings, sumSubtotalColumn, undefined, onBrush),
    ).toBe(true);
  });

  // Binned dimensions default to histogram scale (already unbrushable), but
  // users can switch to linear. Bars are centered on the bin start (0 for
  // "0-10"), so a brush would filter the wrong range
  it("returns false when the x-axis dimension is binned, even on a linear scale", () => {
    const series = [
      createMockSingleSeries(
        {},
        { data: { cols: [binnedQuantityColumn, sumSubtotalColumn] } },
      ),
    ];

    expect(
      canBrush(series, baseSettings, binnedQuantityColumn, onChangeCardAndRun),
    ).toBe(false);
  });
});

describe("getBrushClickObject", () => {
  // mock element
  const chartElement = {
    getBoundingClientRect: () => ({
      left: 100,
      top: 50,
      width: 400,
      height: 200,
      right: 500,
      bottom: 250,
      x: 100,
      y: 50,
      toJSON: () => ({}),
    }),
  } as HTMLElement;

  it("builds a temporal brush click object with naive wall-clock strings and sorted bounds", () => {
    const chartModel = createMockCartesianChartModel({
      dimensionModel: {
        column: createdAtColumn,
        columnIndex: 0,
        columnByCardId: { [CARD_ID]: createdAtColumn },
        columns: [createdAtColumn],
      },
      xAxisModel: {
        axisType: "time",
        toEChartsAxisValue: (value) => String(value),
        fromEChartsAxisValue: (value) => dayjs.utc(value),
        interval: { unit: "month", count: 1 },
        intervalsCount: 12,
        range: [dayjs.utc("2020-01-01"), dayjs.utc("2020-12-01")],
        formatter: String,
      },
    });
    // mock event
    const event = {
      areas: [
        {
          brushType: "lineX",
          coordRange: [Date.UTC(2020, 2, 1), Date.UTC(2020, 0, 1)],
          range: [40, 180],
        },
      ],
    } as EChartsSeriesBrushEndEvent;

    const clicked = getBrushClickObject(chartModel, event, chartElement, {});

    expect(clicked?.brushRange).toEqual({
      type: "temporal",
      start: "2020-01-01T00:00:00",
      end: "2020-03-01T00:00:00",
    });
    expect(clicked?.column).toBe(createdAtColumn);
    expect(clicked?.event.clientX).toBe(280);
    expect(clicked?.event.clientY).toBe(150);
  });

  it("builds a numeric brush click object with sorted bounds", () => {
    const priceColumn = createMockColumn({
      name: "PRICE",
      source: "breakout",
      base_type: "type/Integer",
      effective_type: "type/Integer",
    });
    const chartModel = createMockCartesianChartModel({
      dimensionModel: {
        column: priceColumn,
        columnIndex: 0,
        columnByCardId: { [CARD_ID]: priceColumn },
        columns: [priceColumn],
      },
      xAxisModel: {
        axisType: "value",
        toEChartsAxisValue: (value) =>
          typeof value === "number" ? value : null,
        fromEChartsAxisValue: (value) => value,
        extent: [0, 10],
        interval: 1,
        intervalsCount: 10,
        isPadded: false,
        formatter: String,
      },
    });
    // mock event
    const event = {
      areas: [
        {
          brushType: "lineX",
          coordRange: [4, 1],
          range: [20, 90],
        },
      ],
    } as EChartsSeriesBrushEndEvent;

    const clicked = getBrushClickObject(chartModel, event, chartElement, {});

    expect(clicked?.brushRange).toEqual({
      type: "numeric",
      start: 1,
      end: 4,
    });
    expect(clicked?.column).toBe(priceColumn);
  });
});

describe("getAdjustedBrushEndEvent", () => {
  const jan = "2020-01-01T00:00:00Z";
  const feb = "2020-02-01T00:00:00Z";
  const mar = "2020-03-01T00:00:00Z";
  const apr = "2020-04-01T00:00:00Z";
  const janMs = Date.UTC(2020, 0, 1);
  const febMs = Date.UTC(2020, 1, 1);
  const marMs = Date.UTC(2020, 2, 1);
  const aprMs = Date.UTC(2020, 3, 1);

  const timeSeriesChartModel = createMockCartesianChartModel({
    dimensionModel: {
      column: createdAtColumn,
      columnIndex: 0,
      columnByCardId: { [CARD_ID]: createdAtColumn },
      columns: [createdAtColumn],
    },
    xAxisModel: {
      axisType: "time",
      toEChartsAxisValue: (value) => String(value),
      fromEChartsAxisValue: (value) => dayjs.utc(value),
      interval: { unit: "month", count: 1 },
      intervalsCount: 4,
      range: [dayjs.utc(jan), dayjs.utc(apr)],
      formatter: String,
    },
    transformedDataset: [jan, feb, mar, apr].map((value, index) => ({
      [X_AXIS_DATA_KEY]: value,
      [INDEX_KEY]: index,
    })),
  });

  const brushEndEvent = (coordRange: [number, number]) =>
    // getAdjustedBrushEndEvent only reads areas; mouse fields are unused
    ({
      areas: [
        {
          brushType: "lineX",
          coordRange,
          range: [40, 180],
        },
      ],
    }) as unknown as EChartsSeriesBrushEndEvent;

  const brushSelectedEvent = (
    dataIndex: number[],
  ): EChartsSeriesBrushSelectedEvent => ({
    batch: [{ selected: [{ seriesIndex: 0, dataIndex }] }],
  });

  // Mid-January to mid-March: the pixel range covers parts of the Jan and Mar
  // bars without reaching their tick values.
  const partialCoordRange: [number, number] = [
    Date.UTC(2020, 0, 15),
    Date.UTC(2020, 2, 15),
  ];

  it("widens the start to include a highlighted bar whose tick is left of coordRange", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([0, 1, 2]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([
      janMs,
      partialCoordRange[1],
    ]);
  });

  it("widens the end to include a highlighted bar whose tick is right of coordRange", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([1, 2, 3]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([
      partialCoordRange[0],
      aprMs,
    ]);
  });

  it("widens both bounds when highlighted bars sit outside the pixel range", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([0, 1, 2, 3]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([janMs, aprMs]);
  });

  it("takes the min and max dataIndex across series", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      {
        batch: [
          {
            selected: [
              { seriesIndex: 0, dataIndex: [1, 2] },
              { seriesIndex: 1, dataIndex: [0, 3] },
            ],
          },
        ],
      },
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([janMs, aprMs]);
  });

  it("returns the original coordRange when nothing is selected", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual(partialCoordRange);
  });

  it("returns the original coordRange when brushSelected is missing", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      null,
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual(partialCoordRange);
  });

  it("returns the original coordRange for a numeric axis", () => {
    const chartModel = createMockCartesianChartModel({
      xAxisModel: {
        axisType: "value",
        toEChartsAxisValue: (value) =>
          typeof value === "number" ? value : null,
        fromEChartsAxisValue: (value) => value,
        extent: [0, 10],
        interval: 1,
        intervalsCount: 10,
        isPadded: false,
        formatter: String,
      },
      transformedDataset: [0, 1, 2, 3].map((value, index) => ({
        [X_AXIS_DATA_KEY]: value,
        [INDEX_KEY]: index,
      })),
    });

    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent([1.5, 2.5]),
      brushSelectedEvent([0, 1, 2, 3]),
      chartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([1.5, 2.5]);
  });

  it("returns null when coordRange is not a lineX pair", () => {
    // Missing coordRange is the case under test; mouse fields are unused
    const event = {
      areas: [{ brushType: "lineX", range: [40, 180] }],
    } as unknown as EChartsSeriesBrushEndEvent;

    expect(
      getAdjustedBrushEndEvent(
        event,
        brushSelectedEvent([0]),
        timeSeriesChartModel,
      ),
    ).toBeNull();
  });

  it("keeps a bound when the selected index is out of range", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([0, 99]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual([
      janMs,
      partialCoordRange[1],
    ]);
  });

  it("does not shrink the range when selected ticks sit inside coordRange", () => {
    const adjusted = getAdjustedBrushEndEvent(
      brushEndEvent(partialCoordRange),
      brushSelectedEvent([1, 2]),
      timeSeriesChartModel,
    );

    expect(adjusted?.areas[0].coordRange).toEqual(partialCoordRange);
    expect(febMs).toBeGreaterThan(partialCoordRange[0]);
    expect(marMs).toBeLessThan(partialCoordRange[1]);
  });
});

describe("getTooltipModel", () => {
  // The shape produced by funnelToBarTransform and scalarsBarTransform:
  // each series is a separate card with a datapoint at only its own category.
  const createStepSeriesChartModel = (dataset: Datum[]) =>
    createMockCartesianChartModel({
      seriesModels: [
        createMockSeriesModel({ dataKey: "Doohickey", name: "Doohickey" }),
        createMockSeriesModel({ dataKey: "Gadget", name: "Gadget" }),
      ],
      dataset,
      transformedDataset: dataset,
    });

  it("shows only series with a datapoint at the hovered position in the default tooltip (metabase#76933)", () => {
    const chartModel = createStepSeriesChartModel([
      { [X_AXIS_DATA_KEY]: "Doohickey", [INDEX_KEY]: 0, Doohickey: 3976 },
      { [X_AXIS_DATA_KEY]: "Gadget", [INDEX_KEY]: 1, Gadget: 4939 },
    ]);

    const tooltipModel = getTooltipModel(
      chartModel,
      createMockVisualizationSettings({ "graph.tooltip_type": "default" }),
      0,
      "bar",
      "Doohickey",
    );

    expect(tooltipModel?.rows.map((row) => row.name)).toEqual(["Doohickey"]);
  });

  it("keeps series with explicit null values in the default tooltip", () => {
    const chartModel = createStepSeriesChartModel([
      {
        [X_AXIS_DATA_KEY]: "Doohickey",
        [INDEX_KEY]: 0,
        Doohickey: 3976,
        Gadget: null,
      },
      { [X_AXIS_DATA_KEY]: "Gadget", [INDEX_KEY]: 1, Gadget: 4939 },
    ]);

    const tooltipModel = getTooltipModel(
      chartModel,
      createMockVisualizationSettings({ "graph.tooltip_type": "default" }),
      0,
      "bar",
      "Doohickey",
    );

    expect(tooltipModel?.rows.map((row) => row.name)).toEqual([
      "Doohickey",
      "Gadget",
    ]);
  });
});

describe("getTooltipModel for a stack of positive and negative values", () => {
  type SetupOpts = {
    settings?: ComputedVisualizationSettings;
    seriesKeys?: string[];
  };

  const setup = ({
    settings = {},
    seriesKeys = ["new", "back", "quiet"],
  }: SetupOpts = {}) => {
    const dataset: Datum[] = [
      { [X_AXIS_DATA_KEY]: "May", [INDEX_KEY]: 0, new: 10, back: 5, quiet: -4 },
    ];
    return getTooltipModel(
      createMockCartesianChartModel({
        seriesModels: seriesKeys.map((dataKey) =>
          createMockSeriesModel({ dataKey, name: dataKey }),
        ),
        stackModels: [{ axis: "left", display: "bar", seriesKeys }],
        dataset,
        transformedDataset: dataset,
      }),
      createMockVisualizationSettings(settings),
      0,
      "bar",
      "new",
    );
  };

  it("totals the stack, and each side of the axis", () => {
    const tooltipModel = setup();

    expect(tooltipModel?.rows.map((row) => row.name)).toEqual([
      "back",
      "new",
      "Total positive",
      "quiet",
      "Total negative",
    ]);
    expect(tooltipModel?.footer?.name).toBe("Total");
  });

  it("has no total or percentage for a stack of one series", () => {
    const tooltipModel = setup({ seriesKeys: ["new"] });

    expect(tooltipModel?.rows.map((row) => [row.name, ...row.values])).toEqual([
      ["new", "10"],
    ]);
    expect(tooltipModel?.footer).toBeUndefined();
  });

  it("has no totals, or percentages of them, when the chart turns them off", () => {
    const tooltipModel = setup({
      settings: { "graph.tooltip_show_stack_totals": false },
    });

    expect(tooltipModel?.rows.map((row) => [row.name, ...row.values])).toEqual([
      ["back", "5"],
      ["new", "10"],
      ["quiet", "-4"],
    ]);
    expect(tooltipModel?.footer).toBeUndefined();
  });
});

describe("row chart folded Other row", () => {
  const COUNT_KEY = "count";
  const SUM_KEY = "sum";

  const categoryColumn = createMockColumn({
    name: "CATEGORY",
    display_name: "Category",
    source: "breakout",
    base_type: "type/Text",
    effective_type: "type/Text",
  });
  const countColumn = createMockColumn({
    name: COUNT_KEY,
    source: "aggregation",
    base_type: "type/Integer",
    effective_type: "type/Integer",
  });
  const sumColumn = createMockColumn({
    name: SUM_KEY,
    source: "aggregation",
    base_type: "type/Integer",
    effective_type: "type/Integer",
  });

  interface ExtraSeries {
    dataKey: string;
    values: number[];
    visible?: boolean;
  }

  interface SetupOpts {
    counts?: number[];
    sums?: number[];
    extraSeries?: ExtraSeries[];
    dimensionColumn?: DatasetColumn;
  }

  // Categories C1, C2, … where C1 is kept and the rest fold into "Other".
  const getFoldedChartModel = ({
    counts = [50, 10, 30, 20, 40],
    sums,
    extraSeries = [],
    dimensionColumn = categoryColumn,
  }: SetupOpts = {}) => {
    const dataset: Datum[] = counts.map((count, index) => ({
      [X_AXIS_DATA_KEY]: `C${index + 1}`,
      [COUNT_KEY]: count,
      ...(sums && { [SUM_KEY]: sums[index] }),
      ...Object.fromEntries(
        extraSeries.map(({ dataKey, values }) => [dataKey, values[index]]),
      ),
    }));
    const seriesModels = [
      createMockSeriesModel({ dataKey: COUNT_KEY, column: countColumn }),
      ...(sums
        ? [createMockSeriesModel({ dataKey: SUM_KEY, column: sumColumn })]
        : []),
      ...extraSeries.map(({ dataKey, visible = true }) =>
        createMockSeriesModel({
          dataKey,
          visible,
          column: createMockColumn({
            name: dataKey,
            source: "aggregation",
            base_type: "type/Integer",
            effective_type: "type/Integer",
          }),
        }),
      ),
    ];
    const visibleSeriesCount = seriesModels.filter(
      (seriesModel) => seriesModel.visible,
    ).length;
    // Two rows fit: unstacked, each row needs a band per visible series.
    const chartHeight = 2 * ROW_CHART_MIN_BAR_HEIGHT * visibleSeriesCount;
    return foldRowChartModel(
      {
        ...createMockCartesianChartModel({
          dimensionModel: {
            column: dimensionColumn,
            columnIndex: 0,
            columnByCardId: {},
            columns: [dimensionColumn],
          },
          seriesModels,
          dataset,
          transformedDataset: dataset.map((datum, index) => ({
            ...datum,
            [INDEX_KEY]: index,
          })),
        }),
        stackedLabelsFormatters: {},
        dataDensity: {
          type: "combo",
          seriesDataKeysWithLabels: [],
          stackedDisplayWithLabels: [],
          numberOfDotsBySeriesKey: {},
          averageLabelWidth: 0,
          totalNumberOfLabels: 0,
        },
      },
      chartHeight,
      createMockVisualizationSettings(),
    );
  };

  const createMouseEvent = (dataIndex: number) =>
    // A partial ECharts event: only these fields are read by the helpers under test.
    ({
      dataIndex,
      seriesId: COUNT_KEY,
      event: { event: new MouseEvent("click") },
    }) as EChartsSeriesMouseEvent;

  const OTHER_INDEX = 1;

  const getFoldedRowTooltip = (
    chartModel: ReturnType<typeof getFoldedChartModel>,
    seriesDataKey = COUNT_KEY,
  ) =>
    getTooltipModel(
      chartModel,
      createMockVisualizationSettings(),
      OTHER_INDEX,
      "row",
      seriesDataKey,
    );

  const getRowTexts = (tooltipModel: EChartsTooltipModel | null) =>
    tooltipModel?.rows.map((row) => [row.name, ...row.values]);

  it("names the Other row in its tooltip", () => {
    const tooltipModel = getFoldedRowTooltip(getFoldedChartModel());

    expect(tooltipModel?.header).toBe("Other (4)");
  });

  it("lists the folded categories in chart order, with their total", () => {
    const tooltipModel = getFoldedRowTooltip(getFoldedChartModel());

    expect(getRowTexts(tooltipModel)).toEqual([
      ["C2", "10"],
      ["C3", "30"],
      ["C4", "20"],
      ["C5", "40"],
    ]);
    expect(tooltipModel?.footer).toEqual({ name: "Total", values: ["100"] });
  });

  it("lists every folded category, however many there are", () => {
    // C1 is kept; C2 (1) … C15 (14) fold.
    const foldedCounts = Array.from({ length: 14 }, (_, i) => i + 1);

    const tooltipModel = getFoldedRowTooltip(
      getFoldedChartModel({ counts: [100, ...foldedCounts] }),
    );

    expect(getRowTexts(tooltipModel)).toEqual(
      foldedCounts.map((count) => [`C${count + 1}`, String(count)]),
    );
    expect(tooltipModel?.footer).toEqual({ name: "Total", values: ["105"] });
  });

  it("lists every series' values, the hovered series first, when there are several series", () => {
    const chartModel = getFoldedChartModel({
      counts: [50, 10, 30, 20, 40],
      sums: [1, 400, 100, 300, 200],
    });

    const tooltipModel = getFoldedRowTooltip(chartModel, SUM_KEY);

    expect(getRowTexts(tooltipModel)).toEqual([
      ["", "name for sum", "name for count"],
      ["C2", "400", "10"],
      ["C3", "100", "30"],
      ["C4", "300", "20"],
      ["C5", "200", "40"],
    ]);
    expect(tooltipModel?.footer).toEqual({
      name: "Total",
      values: ["1,000", "100"],
    });
  });

  it("leaves hidden series out of the Other tooltip", () => {
    const chartModel = getFoldedChartModel({
      sums: [1, 400, 100, 300, 200],
      extraSeries: [
        { dataKey: "avg", values: [5, 4, 3, 2, 1] },
        { dataKey: "max", values: [9, 9, 9, 9, 9], visible: false },
      ],
    });

    const tooltipModel = getFoldedRowTooltip(chartModel);

    expect(tooltipModel?.rows[0].values).toEqual([
      "name for count",
      "name for sum",
      "name for avg",
    ]);
  });

  it("lists every visible series, however many there are", () => {
    const chartModel = getFoldedChartModel({
      sums: [1, 400, 100, 300, 200],
      extraSeries: [
        { dataKey: "avg", values: [5, 4, 3, 2, 1] },
        { dataKey: "max", values: [9, 8, 7, 6, 5] },
      ],
    });

    const tooltipModel = getFoldedRowTooltip(chartModel);

    expect(getRowTexts(tooltipModel)).toEqual([
      ["", "name for count", "name for sum", "name for avg", "name for max"],
      ["C2", "10", "400", "4", "8"],
      ["C3", "30", "100", "3", "7"],
      ["C4", "20", "300", "2", "6"],
      ["C5", "40", "200", "1", "5"],
    ]);
    expect(tooltipModel?.footer).toEqual({
      name: "Total",
      values: ["100", "1,000", "10", "26"],
    });
  });

  it("reports hovering the Other row, so the rest of the chart dims", () => {
    const chartModel = getFoldedChartModel();

    expect(getSeriesHovered(chartModel, createMouseEvent(OTHER_INDEX))).toEqual(
      { index: 0, datumIndex: OTHER_INDEX },
    );
  });

  it("drills into the Other row by filtering to its folded categories", () => {
    const chartModel = getFoldedChartModel();

    expect(
      getSeriesClickData(chartModel, {}, createMouseEvent(OTHER_INDEX)),
    ).toMatchObject({
      column: countColumn,
      value: 100,
      dimensions: [{ column: categoryColumn, value: ["C2", "C3", "C4", "C5"] }],
    });
  });

  it("does not drill into the Other row of a binned dimension, whose drills take one bin", () => {
    const binnedColumn = createMockColumn({
      ...categoryColumn,
      base_type: "type/Float",
      effective_type: "type/Float",
      binning_info: { binning_strategy: "num-bins", num_bins: 100 },
    });
    const chartModel = getFoldedChartModel({ dimensionColumn: binnedColumn });

    expect(
      getSeriesClickData(chartModel, {}, createMouseEvent(OTHER_INDEX)),
    ).toBeNull();
  });

  it("drills into a kept row by its own category", () => {
    const chartModel = getFoldedChartModel();

    expect(
      getSeriesClickData(chartModel, {}, createMouseEvent(0)),
    ).not.toBeNull();
  });
});

describe("getGoalLineHoverData", () => {
  const createMarkerElement = () =>
    document.createElementNS("http://www.w3.org/2000/svg", "path");

  const settings = createMockVisualizationSettings({
    "graph.goal_value": 25000,
    "graph.goal_label": "Goal",
  });

  it("shows the goal label and formatted value when the marker is hovered", () => {
    const hoverData = getGoalLineHoverData(
      settings,
      createMarkerElement(),
      (value) => `${value} orders`,
    );

    expect(hoverData?.data).toEqual([
      { col: null, key: "Goal", value: "25000 orders" },
    ]);
  });

  it("anchors the tooltip to the hovered marker element", () => {
    const marker = createMarkerElement();

    expect(getGoalLineHoverData(settings, marker)?.element).toBe(marker);
  });
});

describe("getGoalFormatter", () => {
  const formatLeft: AxisFormatter = (value) => `left ${value}`;
  const formatRight: AxisFormatter = (value) => `right ${value}`;

  it("formats the goal with the left axis when there is one", () => {
    const formatGoal = getGoalFormatter({
      leftAxisModel: { formatGoal: formatLeft },
      rightAxisModel: { formatGoal: formatRight },
    });

    expect(formatGoal).toBe(formatLeft);
  });

  it("formats the goal with the right axis when it is the only axis", () => {
    const formatGoal = getGoalFormatter({
      leftAxisModel: null,
      rightAxisModel: { formatGoal: formatRight },
    });

    expect(formatGoal).toBe(formatRight);
  });
});
