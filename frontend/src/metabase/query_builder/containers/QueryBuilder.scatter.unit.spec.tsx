import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { DatasetColumn, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  createOrdersCreatedAtDatasetColumn,
  createOrdersDiscountDatasetColumn,
  createOrdersIdDatasetColumn,
  createOrdersProductIdDatasetColumn,
  createOrdersQuantityDatasetColumn,
  createOrdersSubtotalDatasetColumn,
  createOrdersTaxDatasetColumn,
  createOrdersTotalDatasetColumn,
  createOrdersUserIdDatasetColumn,
  createProductsCategoryDatasetColumn,
  createProductsRatingDatasetColumn,
} from "metabase-types/api/mocks/presets";

import {
  assertTooltipRow,
  createAggregationColumn,
  createDataset,
  createStructuredQuery,
  getChart,
  getChartElementPoint,
  getChartElements,
  getDataLabels,
  getSettingsSidebar,
  getStage,
  getTooltip,
  getTooltipHeader,
  hoverChartPoint,
  isSymbol,
  openSettingsTab,
  setupAdhocQuestion,
} from "./charts.setup.spec";
import { setup } from "./test-utils";

registerVisualizations();

const FIRST_SERIES_COLOR = "#509EE3";
const SECOND_SERIES_COLOR = "#A989C5";
const WIDGET_COLOR = "#F2A86F";

const isCircle = (fill?: string) => isSymbol("circle", fill);

function createBreakoutColumn(
  column: DatasetColumn,
  unit: "month" | "year",
): DatasetColumn {
  return {
    ...column,
    source: "breakout",
    unit,
    display_name: unit === "month" ? "Created At: Month" : "Created At: Year",
    field_ref: [
      "field",
      ORDERS.CREATED_AT,
      { "base-type": "type/DateTime", "temporal-unit": unit },
    ],
  };
}

const MONTHS = [
  "2026-01",
  "2026-02",
  "2026-03",
  "2026-04",
  "2026-05",
  "2026-06",
];
const COUNTS = [101, 152, 203, 254, 271, 306];
const DISTINCT_PRODUCTS = [51, 72, 93, 114, 137, 148];
// May 2026, so a tooltip of the first month cannot pass
const HOVERED_MONTH_INDEX = 4;

const COUNT_AND_DISTINCT_BY_MONTH_DATASET = createDataset(
  [
    createBreakoutColumn(createOrdersCreatedAtDatasetColumn(), "month"),
    createAggregationColumn("count", "Count", 0),
    createAggregationColumn("count_2", "Distinct values of Product → ID", 1),
  ],
  MONTHS.map((month, index) => [
    `${month}-01T00:00:00Z`,
    COUNTS[index],
    DISTINCT_PRODUCTS[index],
  ]),
);

const COUNT_AND_DISTINCT_BY_MONTH_QUERY = createStructuredQuery({
  source: { type: "table", id: ORDERS_ID },
  aggregations: [
    { type: "operator", operator: "count", args: [] },
    {
      type: "operator",
      operator: "distinct",
      args: [
        {
          type: "column",
          fieldId: PRODUCTS.ID,
          sourceFieldId: ORDERS.PRODUCT_ID,
        },
      ],
    },
  ],
  breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
});

function isCreatedAtBreakout(
  body: unknown,
  index: number,
  unit: "month" | "year",
) {
  return (
    getStage(body, ["breakout", index, 2]) === ORDERS.CREATED_AT &&
    getStage(body, ["breakout", index, 1, "temporal-unit"]) === unit
  );
}

const isCountAndDistinctByMonthQuery = (body: unknown) =>
  getStage(body, ["source-table"]) === ORDERS_ID &&
  getStage(body, ["aggregation", 0, 0]) === "count" &&
  getStage(body, ["aggregation", 1, 0]) === "distinct" &&
  getStage(body, ["aggregation", 1, 2, 2]) === PRODUCTS.ID &&
  getStage(body, ["aggregation", 1, 2, 1, "source-field"]) ===
    ORDERS.PRODUCT_ID &&
  isCreatedAtBreakout(body, 0, "month") &&
  getStage(body, ["breakout", "length"]) === 1;

async function setupCountAndDistinctByMonth(
  visualizationSettings: VisualizationSettings,
) {
  await setupAdhocQuestion({
    card: createMockUnsavedCard({
      display: "scatter",
      displayIsLocked: true,
      visualization_settings: visualizationSettings,
      dataset_query: COUNT_AND_DISTINCT_BY_MONTH_QUERY,
    }),
    matches: isCountAndDistinctByMonthQuery,
    dataset: COUNT_AND_DISTINCT_BY_MONTH_DATASET,
  });
  const chart = await getChart();
  await waitFor(() =>
    expect(getChartElements(chart, isCircle())).toHaveLength(MONTHS.length * 2),
  );
  return chart;
}

describe("QueryBuilder > scatter chart", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 800 });
  });

  it("should show correct labels in tooltip (metabase#15150)", async () => {
    const chart = await setupCountAndDistinctByMonth({
      "graph.dimensions": ["CREATED_AT"],
      "graph.metrics": ["count", "count_2"],
    });

    // a bubble of the second series, so the first series cannot be the only one shown
    hoverChartPoint(
      chart,
      getChartElementPoint(
        chart,
        isCircle(SECOND_SERIES_COLOR),
        HOVERED_MONTH_INDEX,
      ),
    );
    const tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^May 2026$/);
    assertTooltipRow(tooltip, { name: "Count", value: "271" });
    assertTooltipRow(tooltip, {
      name: "Distinct values of Product → ID",
      value: "137",
    });
  });

  it("should show correct labels in tooltip when display name has manually set (metabase#11395)", async () => {
    const chart = await setupCountAndDistinctByMonth({
      "graph.dimensions": ["CREATED_AT"],
      "graph.metrics": ["count", "count_2"],
      series_settings: {
        count: { title: "Orders count" },
        count_2: { title: "Products count" },
      },
    });

    hoverChartPoint(
      chart,
      getChartElementPoint(
        chart,
        isCircle(FIRST_SERIES_COLOR),
        HOVERED_MONTH_INDEX,
      ),
    );
    const tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^May 2026$/);
    assertTooltipRow(tooltip, { name: "Orders count", value: "271" });
    assertTooltipRow(tooltip, { name: "Products count", value: "137" });
    expect(within(tooltip).queryByText("Count")).not.toBeInTheDocument();
    expect(
      within(tooltip).queryByText("Distinct values of Product → ID"),
    ).not.toBeInTheDocument();
  });

  it("should not show non-hovered breakout series in the tooltip (metabase#50630)", async () => {
    const years = ["2025", "2026", "2027", "2028", "2029"];
    const categories = ["Doohickey", "Gadget", "Gizmo", "Widget"];
    const ratings = [2, 4];
    const countOf = (year: number, category: number, rating: number) =>
      100 + year * 20 + category * 3 + rating * 39;
    // Widget in 2028 with the higher rating
    const HOVERED_COUNT = countOf(3, 3, 1);

    await setupAdhocQuestion({
      card: createMockUnsavedCard({
        display: "scatter",
        displayIsLocked: true,
        visualization_settings: {
          "graph.dimensions": ["CREATED_AT", "CATEGORY"],
          "graph.metrics": ["count"],
        },
        dataset_query: createStructuredQuery({
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "year" },
            {
              type: "column",
              fieldId: PRODUCTS.CATEGORY,
              sourceFieldId: ORDERS.PRODUCT_ID,
            },
            {
              type: "column",
              fieldId: PRODUCTS.RATING,
              sourceFieldId: ORDERS.PRODUCT_ID,
            },
          ],
        }),
      }),
      matches: (body) =>
        getStage(body, ["aggregation", 0, 0]) === "count" &&
        isCreatedAtBreakout(body, 0, "year") &&
        getStage(body, ["breakout", 1, 2]) === PRODUCTS.CATEGORY &&
        getStage(body, ["breakout", 2, 2]) === PRODUCTS.RATING &&
        getStage(body, ["breakout", "length"]) === 3,
      dataset: createDataset(
        [
          createBreakoutColumn(createOrdersCreatedAtDatasetColumn(), "year"),
          createProductsCategoryDatasetColumn({ source: "breakout" }),
          createProductsRatingDatasetColumn({ source: "breakout" }),
          createAggregationColumn("count", "Count", 0),
        ],
        years.flatMap((year, yearIndex) =>
          categories.flatMap((category, categoryIndex) =>
            ratings.map((rating, ratingIndex) => [
              `${year}-01-01T00:00:00Z`,
              category,
              rating,
              countOf(yearIndex, categoryIndex, ratingIndex),
            ]),
          ),
        ),
      ),
    });
    const chart = await getChart();
    await waitFor(() =>
      expect(getChartElements(chart, isCircle())).toHaveLength(
        years.length * categories.length * ratings.length,
      ),
    );

    const isWidgetCircle = isCircle(WIDGET_COLOR);
    const widget2028Circles = getChartElements(chart, isWidgetCircle).filter(
      (_circle, index) => Math.floor(index / ratings.length) === 3,
    );
    // the higher count is drawn higher up
    const [higherCircle] = [...widget2028Circles].sort(
      (a, b) => a.rect.y - b.rect.y,
    );
    hoverChartPoint(chart, {
      x: higherCircle.rect.x + higherCircle.rect.width / 2,
      y: higherCircle.rect.y + higherCircle.rect.height / 2,
    });

    const tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^2028$/);
    assertTooltipRow(tooltip, { name: "Widget", value: String(HOVERED_COUNT) });
    for (const category of ["Gizmo", "Gadget", "Doohickey"]) {
      expect(within(tooltip).queryByText(category)).not.toBeInTheDocument();
    }
  });

  describe("data points (metabase#13247)", () => {
    const COUNT_BY_MONTH_SETTINGS = {
      "graph.metrics": ["count"],
      "graph.dimensions": ["CREATED_AT"],
      "graph.show_values": true,
    };
    // a value that is no y-axis tick
    const DATA_POINT_VALUE = "271";

    it("should not display data points even when enabled in settings", async () => {
      const chart = await setupCountAndDistinctByMonthSingleSeries("scatter");

      await waitFor(() =>
        expect(getChartElements(chart, isCircle())).toHaveLength(MONTHS.length),
      );
      expect(getDataLabels(chart)).toEqual([]);
      expect(
        within(chart).queryByText(DATA_POINT_VALUE),
      ).not.toBeInTheDocument();
    });

    it("should display data points of the same data on a line chart", async () => {
      const chart = await setupCountAndDistinctByMonthSingleSeries("line");

      await waitFor(() =>
        expect(getDataLabels(chart)).toContain(DATA_POINT_VALUE),
      );
    });

    async function setupCountAndDistinctByMonthSingleSeries(
      display: "scatter" | "line",
    ) {
      await setupAdhocQuestion({
        card: createMockUnsavedCard({
          display,
          displayIsLocked: true,
          visualization_settings: COUNT_BY_MONTH_SETTINGS,
          dataset_query: COUNT_AND_DISTINCT_BY_MONTH_QUERY,
        }),
        matches: isCountAndDistinctByMonthQuery,
        dataset: COUNT_AND_DISTINCT_BY_MONTH_DATASET,
      });
      return getChart();
    }
  });

  it("should respect circle size in a visualization (metabase#22929)", async () => {
    const query = `select 1 as size, 1 as x, 5 as y union all
select 10 as size, 2 as x, 5 as y`;
    const createNativeColumn = (name: string) =>
      createMockColumn({
        name,
        display_name: name,
        source: "native",
        base_type: "type/Integer",
        effective_type: "type/Integer",
        field_ref: ["field", name, { "base-type": "type/Integer" }],
      });

    // an ad-hoc native question does not run on its own, so the question is saved
    await setup({
      card: createMockCard({
        id: 1,
        display: "scatter",
        query_type: "native",
        visualization_settings: {
          "scatter.bubble": "SIZE",
          "graph.dimensions": ["X"],
          "graph.metrics": ["Y"],
        },
        dataset_query: Lib.toJsQuery(
          Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query }),
        ),
      }),
      dataset: createDataset(["SIZE", "X", "Y"].map(createNativeColumn), [
        [1, 1, 5],
        [10, 2, 5],
      ]),
    });
    const chart = await getChart();
    await waitFor(() =>
      expect(getChartElements(chart, isCircle())).toHaveLength(2),
    );

    // ordered by X, so the first circle has size 1 and the second size 10
    const [smallCircle, bigCircle] = getChartElements(chart, isCircle()).map(
      ({ rect }) => rect,
    );
    for (const { width, height } of [smallCircle, bigCircle]) {
      expect(width).toBeGreaterThan(0);
      expect(height).toBeCloseTo(width, 1);
    }
    expect(bigCircle.width).toBeGreaterThan(smallCircle.width);
  });

  it("should allow adding non-series columns to the tooltip", async () => {
    const orders = [
      [448, 12, 7, 9.99, 0.5, 10.49, null, "2026-03-11T10:15:00Z", 2],
      [562, 70, 61, 15.69, 0.86, 16.55, null, "2026-07-04T04:57:00Z", 4],
      [903, 33, 14, 99.37, 5.47, 104.84, 3.5, "2027-01-19T21:03:00Z", 6],
    ];
    const allTooltipRows = [
      { name: "Tax", value: "0.86" },
      { name: "ID", value: "562" },
      { name: "User ID", value: "70" },
      { name: "Product ID", value: "61" },
      { name: "Total", value: "16.55" },
      { name: "Discount", value: "(empty)" },
      { name: "Created At", value: "July 4, 2026, 4:57 AM" },
      { name: "Quantity", value: "4" },
    ];
    const columnsToRemove = allTooltipRows.slice(2).map((row) => row.name);

    await setupAdhocQuestion({
      card: createMockUnsavedCard({
        display: "scatter",
        displayIsLocked: true,
        visualization_settings: {
          "graph.metrics": ["TAX"],
          "graph.dimensions": ["SUBTOTAL"],
        },
        dataset_query: createStructuredQuery({
          source: { type: "table", id: ORDERS_ID },
        }),
      }),
      matches: (body) =>
        getStage(body, ["aggregation"]) === undefined &&
        getStage(body, ["breakout"]) === undefined,
      dataset: createDataset(
        [
          createOrdersIdDatasetColumn(),
          createOrdersUserIdDatasetColumn(),
          createOrdersProductIdDatasetColumn(),
          createOrdersSubtotalDatasetColumn(),
          createOrdersTaxDatasetColumn(),
          createOrdersTotalDatasetColumn(),
          createOrdersDiscountDatasetColumn(),
          createOrdersCreatedAtDatasetColumn(),
          createOrdersQuantityDatasetColumn(),
        ],
        orders,
      ),
    });
    const chart = await getChart();
    await waitFor(() =>
      expect(getChartElements(chart, isCircle())).toHaveLength(orders.length),
    );
    // ordered by subtotal: the order with a subtotal of 15.69 comes second
    const hoveredPoint = getChartElementPoint(chart, isCircle(), 1);

    hoverChartPoint(chart, hoveredPoint);
    let tooltip = await screen.findByTestId("echarts-tooltip");
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^15\.69$/);
    allTooltipRows.forEach((row) => assertTooltipRow(tooltip, row));

    await userEvent.click(screen.getByTestId("viz-settings-button"));
    await openSettingsTab("Display");
    for (const columnName of columnsToRemove) {
      await removeTooltipColumn(columnName);
    }

    hoverChartPoint(chart, hoveredPoint);
    await waitFor(() =>
      expect(
        within(getTooltip()).queryByText("Quantity"),
      ).not.toBeInTheDocument(),
    );
    tooltip = getTooltip();
    expect(getTooltipHeader(tooltip)).toHaveTextContent(/^15\.69$/);
    allTooltipRows.slice(0, 2).forEach((row) => assertTooltipRow(tooltip, row));
    for (const columnName of columnsToRemove) {
      expect(within(tooltip).queryByText(columnName)).not.toBeInTheDocument();
    }
  });
});

/** Removes a column from the multiselect named "Enter column names" */
async function removeTooltipColumn(label: string) {
  const columnsInput = within(getSettingsSidebar()).getByRole("textbox", {
    name: "Enter column names",
  });
  // the pills share the group of the input, which has no role
  // eslint-disable-next-line testing-library/no-node-access -- see above
  const pillsGroup = checkNotNull(columnsInput.parentElement);
  const pillLabel = within(pillsGroup).getByText(label);
  const pill = checkNotNull(
    // eslint-disable-next-line testing-library/no-node-access -- a pill of a multiselect has no role or accessible name
    pillLabel.closest<HTMLElement>("[data-with-remove]"),
  );
  // the remove button of a pill is hidden from assistive technology
  await userEvent.click(within(pill).getByRole("button", { hidden: true }));
}
