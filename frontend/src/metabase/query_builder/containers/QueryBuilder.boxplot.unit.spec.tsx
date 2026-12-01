import userEvent from "@testing-library/user-event";
import Color from "color";
import fetchMock, { type CallLog } from "fetch-mock";

import {
  mockGetBoundingClientRect,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import type {
  DatasetColumn,
  TestStageWithSourceSpec,
  VisualizationSettings,
} from "metabase-types/api";
import { createMockUnsavedCard } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  createOrdersCreatedAtDatasetColumn,
  createOrdersIdDatasetColumn,
  createOrdersTotalDatasetColumn,
  createProductsCategoryDatasetColumn,
  createProductsCreatedAtDatasetColumn,
} from "metabase-types/api/mocks/presets";

import {
  type ChartElementMatcher,
  type ChartPoint,
  EMPTY_DATASET,
  assertTooltipRow,
  clickChartPoint,
  createAggregationColumn,
  createDataset,
  createStructuredQuery,
  getChart,
  getChartElementPoint,
  getChartElements,
  getDataLabels,
  getGoalLineMarkers,
  getGoalLines,
  getIn,
  getRequestBody,
  getSettingsSidebar,
  getStage,
  getTooltip,
  getTooltipHeader,
  hoverChartElement,
  hoverChartPoint,
  isGoalMarkerHitArea,
  isSymbol,
  openSettingsTab,
  pickField,
  setupAdhocQuestion,
} from "./charts.setup.spec";

registerVisualizations();

const FIRST_SERIES_COLOR = "#509EE3";
const GIZMO_COLOR = "#A989C5";

const YEARS = ["2025", "2026", "2027", "2028", "2029"];
// counts of orders in the bins of the total, by year
const COUNTS_BY_YEAR = [
  [1, 2, 4, 8, 10],
  [3, 5, 6, 9, 12, 14, 20],
  [2, 4, 6, 8, 10],
  [5, 10, 15, 20, 25],
  [10, 11, 12, 13, 14, 600],
];
const POINTS_COUNT = COUNTS_BY_YEAR.flat().length;
const OUTLIER_COUNT = 600;
const OUTLIER_BIN = 70;

const isBox: ChartElementMatcher = ({ type }) => type === "boxplotBoxPath";
// an animated box has its stroke written as `rgba(…)` rather than hex
const isBoxOfColor =
  (color: string): ChartElementMatcher =>
  (element) =>
    isBox(element) &&
    typeof element.style.stroke === "string" &&
    Color(element.style.stroke).hex() === Color(color).hex();
const isPoint = isSymbol("circle");
const isMeanMarker = isSymbol("diamond");

const countElements = (chart: HTMLElement, matcher: ChartElementMatcher) =>
  getChartElements(chart, matcher).length;

const CREATED_AT_YEAR_COLUMN: DatasetColumn = {
  ...createOrdersCreatedAtDatasetColumn(),
  source: "breakout",
  unit: "year",
  display_name: "Created At: Year",
  field_ref: [
    "field",
    ORDERS.CREATED_AT,
    { "base-type": "type/DateTime", "temporal-unit": "year" },
  ],
};

const TOTAL_BINNED_COLUMN: DatasetColumn = {
  ...createOrdersTotalDatasetColumn(),
  source: "breakout",
  display_name: "Total: 50 bins",
  binning_info: {
    binning_strategy: "num-bins",
    bin_width: 5,
    num_bins: 50,
    min_value: 0,
    max_value: 160,
  },
  field_ref: [
    "field",
    ORDERS.TOTAL,
    {
      "base-type": "type/Float",
      binning: { strategy: "num-bins", "num-bins": 50 },
    },
  ],
};

const CATEGORY_COLUMN = createProductsCategoryDatasetColumn({
  source: "breakout",
  display_name: "Product → Category",
  fk_field_id: ORDERS.PRODUCT_ID,
  field_ref: [
    "field",
    PRODUCTS.CATEGORY,
    { "base-type": "type/Text", "source-field": ORDERS.PRODUCT_ID },
  ],
});

const COUNT_COLUMN = createAggregationColumn("count", "Count", 0);

const COUNT_BREAKOUT = {
  type: "operator",
  operator: "count",
  args: [],
} as const;
const CREATED_AT_YEAR_BREAKOUT = {
  type: "column",
  name: "CREATED_AT",
  unit: "year",
} as const;
const TOTAL_50_BINS_BREAKOUT = {
  type: "column",
  name: "TOTAL",
  binning: { strategy: "num-bins", numBins: 50 },
} as const;

const COUNT_BY_YEAR_AND_TOTAL_STAGE: TestStageWithSourceSpec = {
  source: { type: "table", id: ORDERS_ID },
  aggregations: [COUNT_BREAKOUT],
  breakouts: [CREATED_AT_YEAR_BREAKOUT, TOTAL_50_BINS_BREAKOUT],
};

const COUNT_BY_YEAR_AND_TOTAL_DATASET = createDataset(
  [CREATED_AT_YEAR_COLUMN, TOTAL_BINNED_COLUMN, COUNT_COLUMN],
  YEARS.flatMap((year, yearIndex) =>
    COUNTS_BY_YEAR[yearIndex].map((count, index) => [
      `${year}-01-01T00:00:00Z`,
      count === OUTLIER_COUNT ? OUTLIER_BIN : index * 5,
      count,
    ]),
  ),
);

function isCreatedAtYearBreakout(body: unknown, index: number) {
  return (
    getStage(body, ["breakout", index, 2]) === ORDERS.CREATED_AT &&
    getStage(body, ["breakout", index, 1, "temporal-unit"]) === "year"
  );
}

function isTotal50BinsBreakout(body: unknown, index: number) {
  return (
    getStage(body, ["breakout", index, 2]) === ORDERS.TOTAL &&
    getStage(body, ["breakout", index, 1, "binning", "strategy"]) ===
      "num-bins" &&
    getStage(body, ["breakout", index, 1, "binning", "num-bins"]) === 50
  );
}

function isCountByYearAndTotalQuery(body: unknown) {
  return (
    getStage(body, ["source-table"]) === ORDERS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    isCreatedAtYearBreakout(body, 0) &&
    isTotal50BinsBreakout(body, 1)
  );
}

async function setupCountByYearAndTotal(
  visualizationSettings: VisualizationSettings = {
    "graph.dimensions": ["CREATED_AT"],
  },
) {
  await setupAdhocQuestion({
    card: createMockUnsavedCard({
      display: "boxplot",
      displayIsLocked: true,
      visualization_settings: visualizationSettings,
      dataset_query: createStructuredQuery(COUNT_BY_YEAR_AND_TOTAL_STAGE),
    }),
    matches: (body) =>
      isCountByYearAndTotalQuery(body) &&
      getStage(body, ["aggregation", "length"]) === 1 &&
      getStage(body, ["breakout", "length"]) === 2,
    dataset: COUNT_BY_YEAR_AND_TOTAL_DATASET,
  });
  const chart = await getChart();
  await waitFor(() => expect(countElements(chart, isBox)).toBe(YEARS.length));
  return chart;
}

async function openDisplaySettings() {
  await userEvent.click(screen.getByTestId("viz-settings-button"));
  await openSettingsTab("Display");
}

const getSwitch = (name: string) =>
  within(getSettingsSidebar()).getByRole("switch", { name });
const getRadio = (name: string) =>
  within(getSettingsSidebar()).getByRole("radio", { name });

/** The rows of the box plot tooltip of 2026 in the count fixture */
const COUNT_2026_TOOLTIP_ROWS = [
  { name: "Upper whisker", value: "20" },
  { name: "Q3 (75th percentile)", value: "13" },
  { name: "Median", value: "9" },
  { name: "Mean", value: "9.86" },
  { name: "Q1 (25th percentile)", value: "5.5" },
  { name: "Lower whisker", value: "3" },
];

describe("QueryBuilder > box plot", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 800 });
  });

  it("should render boxplot with tooltips and update chart on display and axis settings changes", async () => {
    const chart = await setupCountByYearAndTotal();

    // By default: Tukey whiskers, outliers shown, mean shown
    expect(countElements(chart, isPoint)).toBe(1);
    expect(countElements(chart, isMeanMarker)).toBe(YEARS.length);

    // the box of 2026, so a tooltip of the first box cannot pass
    hoverChartElement(chart, isBox, 1);
    let tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^2026$/);
    COUNT_2026_TOOLTIP_ROWS.forEach((row) => assertTooltipRow(tooltip, row));

    hoverChartElement(chart, isPoint);
    await waitFor(() =>
      expect(getTooltipHeader(getTooltip())).toHaveTextContent(
        /^2029 \(outlier\)$/,
      ),
    );
    tooltip = getTooltip();
    assertTooltipRow(tooltip, { name: "Count", value: "600" });
    assertTooltipRow(tooltip, { name: "Total: 50 bins", value: "70 – 75" });

    await openDisplaySettings();
    const sidebar = getSettingsSidebar();
    expect(within(sidebar).getByText("Whiskers extend to")).toBeInTheDocument();
    expect(getRadio("1.5 × interquartile range")).toBeChecked();
    expect(getRadio("Outliers only")).toBeChecked();

    await userEvent.click(getRadio("Min/Max"));
    // With Min/Max whiskers, there are no outliers
    await waitFor(() => expect(countElements(chart, isPoint)).toBe(0));
    expect(
      within(sidebar).queryByRole("radio", { name: "Outliers only" }),
    ).not.toBeInTheDocument();
    expect(getRadio("None")).toBeChecked();

    await userEvent.click(getRadio("All points"));
    await waitFor(() =>
      expect(countElements(chart, isPoint)).toBe(POINTS_COUNT),
    );

    await userEvent.click(getRadio("None"));
    await waitFor(() => expect(countElements(chart, isPoint)).toBe(0));

    await userEvent.click(getSwitch("Show mean"));
    await waitFor(() => expect(countElements(chart, isMeanMarker)).toBe(0));
    await userEvent.click(getSwitch("Show mean"));
    await waitFor(() =>
      expect(countElements(chart, isMeanMarker)).toBe(YEARS.length),
    );

    await openSettingsTab("Axes");
    const yAxisLabel = within(sidebar).getByDisplayValue("Count");
    await userEvent.clear(yAxisLabel);
    await userEvent.type(yAxisLabel, "Count Label");
    await userEvent.tab();
    expect(await within(chart).findByText("Count Label")).toBeInTheDocument();

    const xAxisLabel = within(sidebar).getByDisplayValue("Created At: Year");
    await userEvent.clear(xAxisLabel);
    await userEvent.type(xAxisLabel, "Year Label");
    await userEvent.tab();
    expect(await within(chart).findByText("Year Label")).toBeInTheDocument();

    // the outlier stretches the y-axis
    expect(within(chart).getByText("600")).toBeInTheDocument();
    await userEvent.click(getSwitch("Auto y-axis range"));
    // the range that is not automatic defaults to [0, 100]
    await waitFor(() =>
      expect(within(chart).queryByText("600")).not.toBeInTheDocument(),
    );
    expect(within(chart).getByText("100")).toBeInTheDocument();
    expect(within(chart).queryByText("200")).not.toBeInTheDocument();
  });

  it("should show and configure data labels and the goal line", async () => {
    const chart = await setupCountByYearAndTotal();
    await openDisplaySettings();
    expect(getDataLabels(chart)).toEqual([]);

    await userEvent.click(getSwitch("Show values on data points"));
    expect(
      within(getSettingsSidebar()).getByText("Values to display"),
    ).toBeInTheDocument();
    expect(getRadio("Median only")).toBeChecked();

    // the medians of the boxes, but not their other values
    await waitFor(() =>
      expect(getDataLabels(chart)).toEqual(
        expect.arrayContaining(["4", "9", "6", "15", "12.5"]),
      ),
    );
    expect(getDataLabels(chart)).not.toContain("20");
    expect(getDataLabels(chart)).not.toContain("5.5");

    await userEvent.click(getRadio("All"));
    await waitFor(() => expect(getDataLabels(chart)).toContain("20"));
    expect(getDataLabels(chart)).toContain("5.5");

    // the third quartile of 2029 is too close to its median and upper whisker
    expect(getDataLabels(chart)).not.toContain("13.75");
    await userEvent.click(getSwitch("Hide overlapping labels"));
    await waitFor(() => expect(getDataLabels(chart)).toContain("13.75"));

    expect(
      within(getSettingsSidebar()).getByText("Auto formatting"),
    ).toBeInTheDocument();
    await userEvent.click(getRadio("Full"));
    expect(getRadio("Full")).toBeChecked();

    expect(getGoalLines(chart)).toHaveLength(0);
    await userEvent.click(getSwitch("Goal line"));
    const goalValue = within(getSettingsSidebar()).getByLabelText("Goal value");
    await userEvent.clear(goalValue);
    await userEvent.type(goalValue, "100");
    await userEvent.tab();
    const goalLabel = within(getSettingsSidebar()).getByLabelText("Goal label");
    await userEvent.clear(goalLabel);
    await userEvent.type(goalLabel, "Target");
    await userEvent.tab();

    await waitFor(() => expect(getGoalLines(chart).length).toBeGreaterThan(0));
    expect(getGoalLineMarkers(chart).length).toBeGreaterThan(0);
  });

  it("should show the goal in a tooltip when hovering the goal marker", async () => {
    const chart = await setupCountByYearAndTotal({
      "graph.dimensions": ["CREATED_AT"],
      "graph.show_goal": true,
      "graph.goal_value": 100,
      "graph.goal_label": "Target",
    });
    await waitFor(() =>
      expect(getGoalLineMarkers(chart).length).toBeGreaterThan(0),
    );

    hoverChartElement(chart, isGoalMarkerHitArea);
    const tooltip = await screen.findByRole("tooltip");
    expect(within(tooltip).getByText("Target:")).toBeInTheDocument();
    expect(within(tooltip).getByText("100")).toBeInTheDocument();
  });

  describe("multi-series", () => {
    const CATEGORIES = ["Doohickey", "Gadget", "Gizmo", "Widget"];
    // k, 2k, 4k, 7k, 11k: the quartiles, median and mean differ
    const SPREAD = [1, 2, 4, 7, 11];
    const baseOf = (yearIndex: number, categoryIndex: number) =>
      1 + yearIndex + 5 * categoryIndex;

    const CATEGORY_BREAKOUT = {
      type: "column",
      fieldId: PRODUCTS.CATEGORY,
      sourceFieldId: ORDERS.PRODUCT_ID,
    } as const;

    /** One order of the drilled orders, shown only for the right filters */
    const DRILLED_ORDER_ID = 4242;
    const DRILLED_DATASET = createDataset(
      [createOrdersIdDatasetColumn(), createOrdersTotalDatasetColumn()],
      [[DRILLED_ORDER_ID, 79.37]],
    );

    function getFilters(body: unknown) {
      return getStage(body, ["filters"]);
    }

    function isYearFilter(filter: unknown, year: string) {
      return (
        getIn(filter, [0]) === "between" &&
        getIn(filter, [2, 2]) === ORDERS.CREATED_AT &&
        getIn(filter, [2, 1, "temporal-unit"]) === "year" &&
        getIn(filter, [3]) === `${year}-01-01` &&
        getIn(filter, [4]) === `${year}-12-31`
      );
    }

    function isCategoryFilter(filter: unknown, category: string) {
      return (
        getIn(filter, [0]) === "=" &&
        getIn(filter, [2, 2]) === PRODUCTS.CATEGORY &&
        getIn(filter, [2, 1, "source-field"]) === ORDERS.PRODUCT_ID &&
        getIn(filter, [3]) === category
      );
    }

    /**
     * Answers the drill-through query of orders with an order, when the query
     * has exactly the expected filters, and with no rows otherwise
     */
    function setupDrillThroughEndpoint(
      isExpectedFilters: (filters: unknown) => boolean,
    ) {
      fetchMock.modifyRoute("dataset-post", {
        response: (call: CallLog) => {
          const body = getRequestBody(call);
          const isDrilledQuery =
            getStage(body, ["source-table"]) === ORDERS_ID &&
            getStage(body, ["aggregation"]) === undefined &&
            getStage(body, ["breakout"]) === undefined &&
            isExpectedFilters(getFilters(body));
          return isDrilledQuery ? DRILLED_DATASET : EMPTY_DATASET;
        },
      });
    }

    async function drillThroughBox(chart: HTMLElement, point: ChartPoint) {
      clickChartPoint(chart, point);
      await userEvent.click(await screen.findByText("See these Orders"));
      // the drilled orders are shown
      expect(
        await screen.findByText(String(DRILLED_ORDER_ID)),
      ).toBeInTheDocument();
    }

    const getLegendItem = (name: string) =>
      checkNotNull(
        screen
          .getAllByTestId("legend-item")
          .find((item) => within(item).queryByText(name) != null),
      );

    it("should render boxplot with breakout (two dimensions, one metric)", async () => {
      await setupAdhocQuestion({
        card: createMockUnsavedCard({
          display: "boxplot",
          displayIsLocked: true,
          dataset_query: createStructuredQuery({
            ...COUNT_BY_YEAR_AND_TOTAL_STAGE,
            breakouts: [
              CREATED_AT_YEAR_BREAKOUT,
              TOTAL_50_BINS_BREAKOUT,
              CATEGORY_BREAKOUT,
            ],
          }),
        }),
        matches: (body) =>
          isCountByYearAndTotalQuery(body) &&
          getStage(body, ["breakout", 2, 2]) === PRODUCTS.CATEGORY &&
          getStage(body, ["breakout", 2, 1, "source-field"]) ===
            ORDERS.PRODUCT_ID &&
          getStage(body, ["breakout", "length"]) === 3,
        dataset: createDataset(
          [
            CREATED_AT_YEAR_COLUMN,
            TOTAL_BINNED_COLUMN,
            CATEGORY_COLUMN,
            COUNT_COLUMN,
          ],
          YEARS.flatMap((year, yearIndex) =>
            CATEGORIES.flatMap((category, categoryIndex) =>
              SPREAD.map((factor, index) => [
                `${year}-01-01T00:00:00Z`,
                index * 5,
                category,
                factor * baseOf(yearIndex, categoryIndex),
              ]),
            ),
          ),
        ),
      });

      await userEvent.click(screen.getByTestId("viz-settings-button"));
      await openSettingsTab("Data");
      await pickField(0, "Created At: Year");
      await userEvent.click(
        within(getSettingsSidebar()).getByText("Add series breakout"),
      );
      await userEvent.click(
        await screen.findByRole("option", { name: "Product → Category" }),
      );
      await pickField(2, "Count");

      const chart = await getChart();
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(
          YEARS.length * CATEGORIES.length,
        ),
      );
      const legendItems = screen.getAllByTestId("legend-item");
      expect(legendItems).toHaveLength(CATEGORIES.length);
      CATEGORIES.forEach((category, index) =>
        expect(legendItems[index]).toHaveTextContent(category),
      );

      // Gizmo in 2027, so neither the first year nor the first category
      const gizmo2027Point = getChartElementPoint(
        chart,
        isBoxOfColor(GIZMO_COLOR),
        2,
      );
      hoverChartPoint(chart, gizmo2027Point);
      const tooltip = await screen.findByTestId("echarts-tooltip");
      expect(getTooltipHeader(tooltip)).toHaveTextContent(/^2027$/);
      [
        { name: "Product → Category", value: "Gizmo" },
        { name: "Upper whisker", value: "143" },
        { name: "Q3 (75th percentile)", value: "91" },
        { name: "Median", value: "52" },
        { name: "Mean", value: "65" },
        { name: "Q1 (25th percentile)", value: "26" },
        { name: "Lower whisker", value: "13" },
      ].forEach((row) => assertTooltipRow(tooltip, row));

      await userEvent.click(
        within(getLegendItem("Gizmo")).getByLabelText("Hide series"),
      );
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(
          YEARS.length * (CATEGORIES.length - 1),
        ),
      );
      expect(countElements(chart, isBoxOfColor(GIZMO_COLOR))).toBe(0);

      await userEvent.click(
        within(getLegendItem("Gizmo")).getByLabelText("Show series"),
      );
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(
          YEARS.length * CATEGORIES.length,
        ),
      );
      // the shown series animates back in
      await waitFor(() =>
        expect(countElements(chart, isBoxOfColor(GIZMO_COLOR))).toBe(
          YEARS.length,
        ),
      );

      setupDrillThroughEndpoint(
        (filters) =>
          getIn(filters, ["length"]) === 2 &&
          isYearFilter(getIn(filters, [0]), "2027") &&
          isCategoryFilter(getIn(filters, [1]), "Gizmo"),
      );
      await drillThroughBox(
        chart,
        getChartElementPoint(chart, isBoxOfColor(GIZMO_COLOR), 2),
      );
      const filterPills = screen.getAllByTestId("filter-pill");
      expect(filterPills).toHaveLength(2);
      // the name of the date column comes from the metadata of the backend
      expect(filterPills[0]).toHaveTextContent(/is Jan 1 – Dec 31, 2027$/);
      expect(filterPills[1]).toHaveTextContent(/^Product → Category is Gizmo$/);
    });

    it("should render boxplot with two metrics", async () => {
      const sumOf = (count: number) => count * 3 + 1;
      await setupAdhocQuestion({
        card: createMockUnsavedCard({
          display: "boxplot",
          displayIsLocked: true,
          dataset_query: createStructuredQuery({
            ...COUNT_BY_YEAR_AND_TOTAL_STAGE,
            aggregations: [
              COUNT_BREAKOUT,
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "QUANTITY" }],
              },
            ],
          }),
        }),
        matches: (body) =>
          isCountByYearAndTotalQuery(body) &&
          getStage(body, ["aggregation", 1, 0]) === "sum" &&
          getStage(body, ["aggregation", 1, 2, 2]) === ORDERS.QUANTITY &&
          getStage(body, ["aggregation", "length"]) === 2 &&
          getStage(body, ["breakout", "length"]) === 2,
        dataset: createDataset(
          [
            CREATED_AT_YEAR_COLUMN,
            TOTAL_BINNED_COLUMN,
            COUNT_COLUMN,
            createAggregationColumn("sum", "Sum of Quantity", 1),
          ],
          COUNT_BY_YEAR_AND_TOTAL_DATASET.data.rows.map((row) => [
            ...row,
            sumOf(Number(row[2])),
          ]),
        ),
      });

      await userEvent.click(screen.getByTestId("viz-settings-button"));
      await openSettingsTab("Data");
      await pickField(0, "Created At: Year");

      const chart = await getChart();
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(YEARS.length * 2),
      );
      const legendItems = screen.getAllByTestId("legend-item");
      expect(legendItems).toHaveLength(2);
      expect(legendItems[0]).toHaveTextContent("Count");
      expect(legendItems[1]).toHaveTextContent("Sum of Quantity");

      // the box of Count in 2026, so the first year cannot pass
      hoverChartPoint(
        chart,
        getChartElementPoint(chart, isBoxOfColor(FIRST_SERIES_COLOR), 1),
      );
      const tooltip = await screen.findByTestId("echarts-tooltip");
      expect(getTooltipHeader(tooltip)).toHaveTextContent(/^2026$/);
      COUNT_2026_TOOLTIP_ROWS.forEach((row) => assertTooltipRow(tooltip, row));

      await userEvent.click(
        within(getLegendItem("Count")).getByLabelText("Hide series"),
      );
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(YEARS.length),
      );
      expect(countElements(chart, isBoxOfColor(FIRST_SERIES_COLOR))).toBe(0);

      await userEvent.click(
        within(getLegendItem("Count")).getByLabelText("Show series"),
      );
      await waitFor(() =>
        expect(countElements(chart, isBox)).toBe(YEARS.length * 2),
      );
      // the shown series animates back in
      await waitFor(() =>
        expect(countElements(chart, isBoxOfColor(FIRST_SERIES_COLOR))).toBe(
          YEARS.length,
        ),
      );

      setupDrillThroughEndpoint(
        (filters) =>
          getIn(filters, ["length"]) === 1 &&
          isYearFilter(getIn(filters, [0]), "2028"),
      );
      await drillThroughBox(
        chart,
        getChartElementPoint(chart, isBoxOfColor(FIRST_SERIES_COLOR), 3),
      );
      const filterPills = screen.getAllByTestId("filter-pill");
      expect(filterPills).toHaveLength(1);
      expect(filterPills[0]).toHaveTextContent(/is Jan 1 – Dec 31, 2028$/);
    });
  });

  it("should support value formatting, axis settings, and series customization", async () => {
    const PRICE_YEARS = ["2025", "2026", "2027", "2028"];
    const PRODUCT_CATEGORIES = ["Doohickey", "Gadget", "Gizmo", "Widget"];
    // the average prices of the categories, by year
    const PRICES_BY_YEAR = [
      [30, 35, 45, 50],
      [40, 50, 60, 90],
      [42, 46, 58, 70],
      [44, 52, 61, 66],
    ];

    await setupAdhocQuestion({
      card: createMockUnsavedCard({
        display: "boxplot",
        displayIsLocked: true,
        visualization_settings: {
          "graph.dimensions": ["CREATED_AT"],
          "graph.metrics": ["avg"],
          "graph.show_values": true,
        },
        dataset_query: createStructuredQuery({
          source: { type: "table", id: PRODUCTS_ID },
          aggregations: [
            {
              type: "operator",
              operator: "avg",
              args: [{ type: "column", name: "PRICE" }],
            },
          ],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "year" },
            { type: "column", name: "CATEGORY" },
          ],
        }),
      }),
      matches: (body) =>
        getStage(body, ["source-table"]) === PRODUCTS_ID &&
        getStage(body, ["aggregation", 0, 0]) === "avg" &&
        getStage(body, ["aggregation", 0, 2, 2]) === PRODUCTS.PRICE &&
        getStage(body, ["breakout", 0, 2]) === PRODUCTS.CREATED_AT &&
        getStage(body, ["breakout", 0, 1, "temporal-unit"]) === "year" &&
        getStage(body, ["breakout", 1, 2]) === PRODUCTS.CATEGORY,
      dataset: createDataset(
        [
          {
            ...createProductsCreatedAtDatasetColumn(),
            source: "breakout",
            unit: "year",
            display_name: "Created At: Year",
            field_ref: [
              "field",
              PRODUCTS.CREATED_AT,
              { "base-type": "type/DateTime", "temporal-unit": "year" },
            ],
          },
          createProductsCategoryDatasetColumn({ source: "breakout" }),
          createAggregationColumn("avg", "Average of Price", 0, "type/Float"),
        ],
        PRICE_YEARS.flatMap((year, yearIndex) =>
          PRODUCT_CATEGORIES.map((category, categoryIndex) => [
            `${year}-01-01T00:00:00Z`,
            category,
            PRICES_BY_YEAR[yearIndex][categoryIndex],
          ]),
        ),
      ),
    });
    const chart = await getChart();
    await waitFor(() =>
      expect(countElements(chart, isBox)).toBe(PRICE_YEARS.length),
    );
    // the median of 2026 without currency
    await waitFor(() => expect(getDataLabels(chart)).toContain("55"));

    await userEvent.click(screen.getByTestId("viz-settings-button"));
    await openSettingsTab("Data");
    await userEvent.click(screen.getByTestId("settings-avg"));
    await userEvent.click(await screen.findByText("Formatting"));
    await userEvent.click(
      within(
        await screen.findByTestId("chart-settings-widget-number_style"),
      ).getByText("$1.23"),
    );

    await waitFor(() => expect(getDataLabels(chart)).toContain("$55.00"));
    expect(getDataLabels(chart)).not.toContain("55");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    // the box of 2026, so the first year cannot pass
    hoverChartElement(chart, isBox, 1);
    const tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^2026$/);
    [
      { name: "Upper whisker", value: "$90.00" },
      { name: "Q3 (75th percentile)", value: "$67.50" },
      { name: "Median", value: "$55.00" },
      { name: "Mean", value: "$60.00" },
      { name: "Q1 (25th percentile)", value: "$47.50" },
      { name: "Lower whisker", value: "$40.00" },
    ].forEach((row) => assertTooltipRow(tooltip, row));

    await userEvent.click(screen.getByTestId("viz-settings-button"));
    await openSettingsTab("Axes");
    // pinned to zero by default
    const ZERO_TICK = /^\$0(\.00)?$/;
    expect(within(chart).getByText(ZERO_TICK)).toBeInTheDocument();
    expect(within(chart).getByText("$20.00")).toBeInTheDocument();
    await userEvent.click(getSwitch("Unpin from zero"));
    // the prices start at $30
    await waitFor(() =>
      expect(within(chart).queryByText(ZERO_TICK)).not.toBeInTheDocument(),
    );
    expect(within(chart).queryByText("$20.00")).not.toBeInTheDocument();
  });
});
