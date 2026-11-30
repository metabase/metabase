import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import { setupNativeQuerySnippetEndpoints } from "__support__/server-mocks";
import {
  act,
  createMockDOMRect,
  fireEvent,
  mockGetBoundingClientRect,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { PLUGIN_APP_INIT_FUNCTIONS } from "metabase/plugins";
import { mutateColors } from "metabase/ui/colors/colors";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Dataset,
  DatasetColumn,
  EnterpriseSettings,
  RowValue,
  Settings,
  TestStageWithSourceSpec,
  TokenFeatures,
  UnsavedCard,
  VisualizationDisplay,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createOrdersCreatedAtDatasetColumn,
  createPeopleSourceField,
  createProductsCategoryDatasetColumn,
  createProductsRatingDatasetColumn,
  createProductsTableDatasetColumns,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  assertTooltipRow,
  getChartElements,
  getElementFill,
  getElementLabel,
  hoverChartElement,
} from "./echarts.setup.spec";
import { setup, waitForQueryToStart } from "./test-utils";

// The global mock of NativeQueryEditor has no run button. This file runs a
// native question with the real editor's button, as a user does.
jest.unmock("metabase/querying/components/NativeQueryEditor");

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["pie", "table"]));

function getRequestBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body));
}

/** Reads a nested value of a request body, or undefined when it is missing */
function getIn(value: unknown, path: (string | number)[]): unknown {
  return path.reduce<unknown>(
    (current, key) =>
      current != null && typeof current === "object" && key in current
        ? Reflect.get(current, key)
        : undefined,
    value,
  );
}

function getStage(body: unknown, path: (string | number)[]) {
  return getIn(body, ["stages", 0, ...path]);
}

function createDataset(cols: DatasetColumn[], rows: RowValue[][]): Dataset {
  return createMockDataset({
    data: createMockDatasetData({ cols, rows }),
    row_count: rows.length,
  });
}

const EMPTY_DATASET = createDataset([], []);

const COUNT_COLUMN = createMockColumn({
  name: "count",
  display_name: "Count",
  source: "aggregation",
  base_type: "type/BigInteger",
  effective_type: "type/BigInteger",
  semantic_type: "type/Quantity",
  field_ref: ["aggregation", 0],
});

const CATEGORY_COLUMN = createProductsCategoryDatasetColumn({
  source: "breakout",
});

const COUNT_BY_CATEGORY_ROWS: RowValue[][] = [
  ["Doohickey", 42],
  ["Gadget", 53],
  ["Gizmo", 51],
  ["Widget", 54],
];

const COUNT_BY_CATEGORY_STAGE: TestStageWithSourceSpec = {
  source: { type: "table", id: PRODUCTS_ID },
  aggregations: [{ type: "operator", operator: "count", args: [] }],
  breakouts: [{ type: "column", name: "CATEGORY" }],
};

function isCountByCategoryQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === PRODUCTS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 1 &&
    getStage(body, ["breakout", 0, 2]) === PRODUCTS.CATEGORY
  );
}

function createStructuredQuery(stage: TestStageWithSourceSpec) {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, { stages: [stage] }),
  );
}

interface AdhocQuestionOpts {
  stage?: TestStageWithSourceSpec;
  nativeQuery?: string;
  display?: VisualizationDisplay;
  /** Returns the rows for a query that the test expects, or null otherwise */
  getDataset: (body: unknown) => Dataset | null;
  tokenFeatures?: Partial<TokenFeatures>;
  settings?: VisualizationSettings;
  instanceSettings?: Partial<Settings | EnterpriseSettings>;
  hasEnterprisePlugins?: boolean;
}

function createNativeQuery(query: string) {
  return Lib.toJsQuery(Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query }));
}

/**
 * Opens an ad-hoc question with a locked display, as `visitQuestionAdhoc` does
 * in e2e tests. POST /api/dataset returns the rows that `getDataset` gives for
 * the request body, and no rows for any other query.
 */
async function setupAdhocQuestion({
  stage,
  nativeQuery,
  display = "pie",
  settings = {},
  getDataset,
  tokenFeatures,
  instanceSettings,
  hasEnterprisePlugins,
}: AdhocQuestionOpts) {
  const card: UnsavedCard = createMockUnsavedCard({
    display,
    displayIsLocked: true,
    visualization_settings: settings,
    dataset_query:
      nativeQuery != null
        ? createNativeQuery(nativeQuery)
        : createStructuredQuery(checkNotNull(stage)),
  });
  if (nativeQuery != null) {
    // the real editor loads snippets for autocomplete
    setupNativeQuerySnippetEndpoints();
  }
  const result = await setup({
    card,
    initialRoute: `/question#${serializeCardForUrl(card, { includeDisplayIsLocked: true })}`,
    waitForLoad: false,
    tokenFeatures,
    settings: instanceSettings,
    hasEnterprisePlugins,
    // the sample database of e2e tests runs queries as the user changes them
    database: createSampleDatabase({ auto_run_queries: true }),
  });
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) =>
      getDataset(getRequestBody(call)) ?? EMPTY_DATASET,
  });
  await waitForLoaderToBeRemoved();
  await waitForQueryToStart();
  if (nativeQuery != null) {
    // an ad-hoc native question does not run as it opens
    const editor = await screen.findByTestId("native-query-editor-container");
    await userEvent.click(
      await within(editor).findByRole("button", { name: "Get Answer" }),
    );
  }
  await waitFor(() =>
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1),
  );
  await act(() => fetchMock.callHistory.flush(true));
  return result;
}

const getChart = () => screen.findByTestId("chart-container");
const getLegend = () => screen.getByTestId("chart-legend");
const getVisualizationRoot = () =>
  screen.getByTestId("query-visualization-root");
const getSettingsSidebar = () => screen.getByTestId("chartsettings-sidebar");

function getSectors(chart: HTMLElement) {
  return getChartElements(chart, (element) => element.type === "sector");
}

function getSectorLabels(chart: HTMLElement) {
  return getSectors(chart).map(getElementLabel);
}

function getSectorWithFill(chart: HTMLElement, fill: string) {
  const sectors = getSectors(chart).filter(
    (sector) => getElementFill(sector) === fill,
  );
  expect(sectors).toHaveLength(1);
  return sectors[0];
}

/** The legend item titles, in the order the legend shows them */
function getLegendTitles() {
  return within(getLegend())
    .getAllByTestId("legend-item")
    .map((item) => item.textContent);
}

async function openSettingsSidebar() {
  await userEvent.click(
    within(screen.getByTestId("view-footer")).getByRole("button", {
      name: "Visualization",
    }),
  );
  await userEvent.click(
    within(await screen.findByTestId("Pie-container")).getByLabelText(
      "gear icon",
    ),
  );
  return screen.findByTestId("chartsettings-sidebar");
}

async function openSettingsTab(name: string) {
  await userEvent.click(
    within(getSettingsSidebar()).getByRole("tab", { name }),
  );
}

function getLimitedStage(limit: number): TestStageWithSourceSpec {
  return { ...COUNT_BY_CATEGORY_STAGE, limit };
}

/** The rows of the count by category query, sorted by category, up to the limit */
function getLimitedCountByCategoryDataset(body: unknown) {
  const limit = getStage(body, ["limit"]);
  if (!isCountByCategoryQuery(body) || typeof limit !== "number") {
    return null;
  }
  return createDataset(
    [CATEGORY_COLUMN, COUNT_COLUMN],
    COUNT_BY_CATEGORY_ROWS.slice(0, limit),
  );
}

function getQueryCalls() {
  return fetchMock.callHistory.calls("dataset-post");
}

/** Changes the row limit in the notebook and runs the query again */
async function changeRowLimit(from: number, to: number) {
  await userEvent.click(screen.getByTestId("notebook-button"));
  const limitInput = within(
    await screen.findByTestId("step-limit-0-0"),
  ).getByDisplayValue(String(from));
  await userEvent.clear(limitInput);
  await userEvent.type(limitInput, String(to));
  await userEvent.tab();

  const callCount = getQueryCalls().length;
  await userEvent.click(screen.getByRole("button", { name: "Visualize" }));
  await waitFor(() => expect(getQueryCalls()).toHaveLength(callCount + 1));
  const lastBody = getRequestBody(getQueryCalls()[callCount]);
  expect(getStage(lastBody, ["limit"])).toBe(to);
  await act(() => fetchMock.callHistory.flush(true));
}

async function expectLegendTitles(titles: string[]) {
  await waitFor(() => expect(getLegendTitles()).toEqual(titles));
}

/** Checks the legend items, in any order */
async function expectLegendItems(titles: string[]) {
  await waitFor(() =>
    expect([...getLegendTitles()].sort()).toEqual([...titles].sort()),
  );
}

const ITEM_HEIGHT = 40;
const CHART_RECT = { width: 1000, height: 800 };

/**
 * jsdom has no layout. Gives the pie row items of the settings sidebar stacked
 * rects, so that dnd-kit can tell which item a dragged one crosses, and every
 * other element the size of the chart.
 */
function mockPieRowRects() {
  jest
    .spyOn(Element.prototype, "getBoundingClientRect")
    .mockImplementation(function (this: Element) {
      if (!(this instanceof HTMLElement)) {
        return createMockDOMRect(CHART_RECT);
      }
      const isItem = this.dataset.testid?.startsWith("draggable-item-");
      const items = within(this).queryAllByTestId(/^draggable-item-/);
      // an item, or the sortable wrapper of a single item
      const item = isItem ? this : items.length === 1 ? items[0] : null;
      if (item == null) {
        return createMockDOMRect(CHART_RECT);
      }
      const testIds = screen
        .getAllByTestId(/^draggable-item-/)
        .map((item) => item.dataset.testid);
      const y = testIds.indexOf(item.dataset.testid) * ITEM_HEIGHT;
      return createMockDOMRect({
        x: 0,
        y,
        top: y,
        left: 0,
        width: 300,
        height: ITEM_HEIGHT,
        right: 300,
        bottom: y + ITEM_HEIGHT,
      });
    });
}

function getPieRowTitles() {
  return within(getSettingsSidebar())
    .getAllByTestId(/^draggable-item-/)
    .map((item) => item.dataset.testid?.replace("draggable-item-", ""));
}

async function dragPieRow({ from, to }: { from: number; to: number }) {
  const items = within(getSettingsSidebar()).getAllByTestId(/^draggable-item-/);
  const testId = items[from].dataset.testid ?? "";
  const startY = from * ITEM_HEIGHT + ITEM_HEIGHT / 2;
  // dnd-kit picks the item the dragged one overlaps most
  const endY = to * ITEM_HEIGHT + (ITEM_HEIGHT * 3) / 4;

  fireEvent.mouseDown(items[from], { button: 0, clientX: 10, clientY: startY });
  fireEvent.mouseMove(document, { clientX: 10, clientY: startY + 20 });
  fireEvent.mouseMove(document, { clientX: 10, clientY: endY });
  fireEvent.mouseUp(document, { clientX: 10, clientY: endY });
  // the drag overlay renders a copy of the item until its drop animation ends
  await waitFor(() => expect(screen.getAllByTestId(testId)).toHaveLength(1));
}

async function renamePieRow(from: string, to: string) {
  await userEvent.click(
    within(getSettingsSidebar()).getByTestId(`${from}-settings-button`),
  );
  const input = await screen.findByDisplayValue(from);
  await userEvent.clear(input);
  await userEvent.type(input, to);
  await userEvent.tab();
}

const CATEGORIES = ["Doohickey", "Gadget", "Gizmo", "Widget"];
const SOURCES = ["Affiliate", "Facebook", "Google", "Organic", "Twitter"];
const YEARS = ["2025", "2026", "2027", "2028", "2029"];

const IMPLICIT_CATEGORY_COLUMN = createProductsCategoryDatasetColumn({
  source: "breakout",
  display_name: "Product → Category",
  fk_field_id: ORDERS.PRODUCT_ID,
  field_ref: [
    "field",
    PRODUCTS.CATEGORY,
    { "base-type": "type/Text", "source-field": ORDERS.PRODUCT_ID },
  ],
});

const IMPLICIT_SOURCE_COLUMN = createMockColumn({
  ...createPeopleSourceField(),
  id: PEOPLE.SOURCE,
  source: "breakout",
  display_name: "User → Source",
  fk_field_id: ORDERS.USER_ID,
  field_ref: [
    "field",
    PEOPLE.SOURCE,
    { "base-type": "type/Text", "source-field": ORDERS.USER_ID },
  ],
});

function createCreatedAtColumn(unit: "year" | "day-of-week" | "month") {
  return createOrdersCreatedAtDatasetColumn({
    source: "breakout",
    unit,
    display_name: {
      year: "Created At: Year",
      "day-of-week": "Created At: Day of week",
      month: "Created At: Month",
    }[unit],
    ...(unit === "day-of-week" && {
      base_type: "type/Integer",
      effective_type: "type/Integer",
    }),
    field_ref: [
      "field",
      ORDERS.CREATED_AT,
      { "base-type": "type/DateTime", "temporal-unit": unit },
    ],
  });
}

/** Splits a count over the categories, the remainder going to Widget */
function splitOverCategories(count: number, shares = [0.22, 0.26, 0.24]) {
  const parts = shares.map((share) => Math.round(count * share));
  return [...parts, count - parts.reduce((sum, part) => sum + part, 0)];
}

// orders by year and user source. In 2027 only Facebook has more than 20.6%
// of the orders, so the other sources make up the "Other" slice of 2027.
const COUNTS_BY_YEAR_AND_SOURCE: Record<string, number[]> = {
  "2025": [100, 50, 30, 20, 10],
  "2026": [400, 700, 500, 600, 407],
  "2027": [1046, 1223, 1195, 1180, 1190],
  "2028": [1270, 1300, 1350, 1328, 1330],
  "2029": [1500, 1200, 1400, 1300, 1106],
};

const THREE_RING_ROWS: RowValue[][] = YEARS.flatMap((year) =>
  SOURCES.flatMap((source, sourceIndex) =>
    splitOverCategories(COUNTS_BY_YEAR_AND_SOURCE[year][sourceIndex]).map(
      (count, categoryIndex): RowValue[] => [
        `${year}-01-01T00:00:00Z`,
        source,
        CATEGORIES[categoryIndex],
        count,
      ],
    ),
  ),
);

const THREE_RING_STAGE: TestStageWithSourceSpec = {
  source: { type: "table", id: ORDERS_ID },
  aggregations: [{ type: "operator", operator: "count", args: [] }],
  breakouts: [
    { type: "column", name: "CREATED_AT", unit: "year" },
    { type: "column", fieldId: PEOPLE.SOURCE, sourceFieldId: ORDERS.USER_ID },
    {
      type: "column",
      fieldId: PRODUCTS.CATEGORY,
      sourceFieldId: ORDERS.PRODUCT_ID,
    },
  ],
};

function isThreeRingQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === ORDERS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 3 &&
    getStage(body, ["breakout", 0, 2]) === ORDERS.CREATED_AT &&
    getStage(body, ["breakout", 0, 1, "temporal-unit"]) === "year" &&
    getStage(body, ["breakout", 1, 2]) === PEOPLE.SOURCE &&
    getStage(body, ["breakout", 1, 1, "source-field"]) === ORDERS.USER_ID &&
    getStage(body, ["breakout", 2, 2]) === PRODUCTS.CATEGORY &&
    getStage(body, ["breakout", 2, 1, "source-field"]) === ORDERS.PRODUCT_ID
  );
}

function getThreeRingDataset(body: unknown) {
  return isThreeRingQuery(body)
    ? createDataset(
        [
          createCreatedAtColumn("year"),
          IMPLICIT_SOURCE_COLUMN,
          IMPLICIT_CATEGORY_COLUMN,
          COUNT_COLUMN,
        ],
        THREE_RING_ROWS,
      )
    : null;
}

const DAYS = [
  "Sunday",
  "Monday",
  "Tuesday",
  "Wednesday",
  "Thursday",
  "Friday",
  "Saturday",
];

// orders by day of week, adding up to 18,760
const COUNTS_BY_DAY = [2678, 2719, 2590, 2776, 2646, 2690, 2661];

function getCategoryCountsOfDay(dayIndex: number) {
  // Wednesday
  if (dayIndex === 3) {
    return [603, 745, 666, 762];
  }
  return splitOverCategories(COUNTS_BY_DAY[dayIndex]);
}

const TWO_RING_STAGE: TestStageWithSourceSpec = {
  source: { type: "table", id: ORDERS_ID },
  aggregations: [{ type: "operator", operator: "count", args: [] }],
  breakouts: [
    { type: "column", name: "CREATED_AT", unit: "day-of-week" },
    {
      type: "column",
      fieldId: PRODUCTS.CATEGORY,
      sourceFieldId: ORDERS.PRODUCT_ID,
    },
  ],
};

function isTwoRingQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === ORDERS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 2 &&
    getStage(body, ["breakout", 0, 2]) === ORDERS.CREATED_AT &&
    getStage(body, ["breakout", 0, 1, "temporal-unit"]) === "day-of-week" &&
    getStage(body, ["breakout", 1, 2]) === PRODUCTS.CATEGORY &&
    getStage(body, ["breakout", 1, 1, "source-field"]) === ORDERS.PRODUCT_ID
  );
}

function getTwoRingDataset(body: unknown) {
  return isTwoRingQuery(body)
    ? createDataset(
        [
          createCreatedAtColumn("day-of-week"),
          IMPLICIT_CATEGORY_COLUMN,
          COUNT_COLUMN,
        ],
        DAYS.flatMap((_day, dayIndex) =>
          getCategoryCountsOfDay(dayIndex).map(
            (count, categoryIndex): RowValue[] => [
              dayIndex + 1,
              CATEGORIES[categoryIndex],
              count,
            ],
          ),
        ),
      )
    : null;
}

/**
 * The sector of a slice of the outer ring. echarts paints the sector of an
 * inner slice before the sectors of its slices in the outer ring.
 */
function getOuterSector(
  chart: HTMLElement,
  innerNames: string[],
  innerName: string,
  outerName: string,
) {
  let currentInnerName: string | undefined;
  const sectors = getSectors(chart).filter((sector) => {
    const label = getElementLabel(sector);
    if (label != null && innerNames.includes(label)) {
      currentInnerName = label;
      return false;
    }
    return currentInnerName === innerName && label === outerName;
  });
  expect(sectors).toHaveLength(1);
  return sectors[0];
}

function getSectorWithLabel(chart: HTMLElement, label: string) {
  const sectors = getSectors(chart).filter(
    (sector) => getElementLabel(sector) === label,
  );
  expect(sectors).toHaveLength(1);
  return sectors[0];
}

const getTooltip = () => screen.findByTestId("echarts-tooltip");

async function expectTooltipHeader(header: string) {
  await waitFor(() =>
    expect(
      within(screen.getByTestId("echarts-tooltip")).getByTestId(
        "echarts-tooltip-header",
      ),
    ).toHaveTextContent(new RegExp(`^${header}$`)),
  );
}

const MONTHLY_STAGE: TestStageWithSourceSpec = {
  source: { type: "table", id: ORDERS_ID },
  aggregations: [{ type: "operator", operator: "count", args: [] }],
  breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
};

function isCountByMonthQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === ORDERS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 1 &&
    getStage(body, ["breakout", 0, 2]) === ORDERS.CREATED_AT &&
    getStage(body, ["breakout", 0, 1, "temporal-unit"]) === "month"
  );
}

function createNativeColumn(name: string, baseType: string): DatasetColumn {
  return createMockColumn({
    name,
    display_name: name,
    source: "native",
    base_type: baseType,
    effective_type: baseType,
    field_ref: ["field", name, { "base-type": baseType }],
  });
}

const NEGATIVE_VALUES_QUERY = `select 'foo' x, -100 y
  union all select 'bar', -100
  union all select 'baz', -200
  union all select 'qux', -200`;

const RATING_COLUMN = createMockColumn({
  ...createProductsRatingDatasetColumn(),
  source: "breakout",
  field_ref: ["field", PRODUCTS.RATING, { "base-type": "type/Float" }],
});

function isCountByRatingQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === PRODUCTS_ID &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 1 &&
    getStage(body, ["breakout", 0, 2]) === PRODUCTS.RATING
  );
}

function isRawProductsQuery(body: unknown) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getStage(body, ["source-table"]) === PRODUCTS_ID &&
    getStage(body, ["aggregation"]) === undefined &&
    getStage(body, ["breakout"]) === undefined
  );
}

describe("QueryBuilder > pie chart", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 800 });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should render a pie chart and mute the other legend items on hover (metabase#12506, metabase#29224)", async () => {
    await setupAdhocQuestion({
      stage: COUNT_BY_CATEGORY_STAGE,
      getDataset: (body) =>
        isCountByCategoryQuery(body)
          ? createDataset(
              [CATEGORY_COLUMN, COUNT_COLUMN],
              COUNT_BY_CATEGORY_ROWS,
            )
          : null,
    });

    const chart = await getChart();
    await waitFor(() => expect(getSectors(chart)).toHaveLength(4));
    expect(within(chart).getByText("Total")).toBeInTheDocument();
    expect(within(chart).getByText("200")).toBeInTheDocument();
    for (const name of ["Doohickey", "Gadget", "Gizmo", "Widget"]) {
      expect(within(getLegend()).getByText(name)).toBeInTheDocument();
    }

    expect(
      within(screen.getByTestId("view-footer")).getByText("Showing 4 rows"),
    ).toBeInTheDocument();

    // not the first legend item, so an item that is always current cannot pass
    await userEvent.hover(within(getLegend()).getByText("Gizmo"));
    const expectedCurrent = [
      ["Doohickey", "false"],
      ["Gadget", "false"],
      ["Gizmo", "true"],
      ["Widget", "false"],
    ];
    for (const [name, current] of expectedCurrent) {
      expect(
        within(getLegend()).getByTestId(`legend-item-${name}`),
      ).toHaveAttribute("aria-current", current);
    }
  });

  it("should not offer column settings or hiding in the data view of a pie chart (metabase#35244)", async () => {
    await setupAdhocQuestion({
      stage: COUNT_BY_CATEGORY_STAGE,
      getDataset: (body) =>
        isCountByCategoryQuery(body)
          ? createDataset(
              [CATEGORY_COLUMN, COUNT_COLUMN],
              COUNT_BY_CATEGORY_ROWS,
            )
          : null,
    });
    await getChart();

    await userEvent.click(screen.getByLabelText("Switch to data"));
    const header = await screen.findByRole("columnheader", { name: "Count" });
    await userEvent.click(within(header).getByText("Count"));

    const clickActions = await screen.findByTestId("click-actions-view");
    expect(
      within(clickActions).getByRole("img", { name: /filter/ }),
    ).toBeInTheDocument();
    expect(
      within(clickActions).queryByRole("img", { name: /gear/ }),
    ).not.toBeInTheDocument();
    expect(
      within(clickActions).queryByRole("img", { name: /eye_crossed_out/ }),
    ).not.toBeInTheDocument();
  });

  it("should offer column settings and hiding for the same column of a table question", async () => {
    await setupAdhocQuestion({
      stage: COUNT_BY_CATEGORY_STAGE,
      display: "table",
      getDataset: (body) =>
        isCountByCategoryQuery(body)
          ? createDataset(
              [CATEGORY_COLUMN, COUNT_COLUMN],
              COUNT_BY_CATEGORY_ROWS,
            )
          : null,
    });

    const header = await screen.findByRole("columnheader", { name: "Count" });
    await userEvent.click(within(header).getByText("Count"));

    const clickActions = await screen.findByTestId("click-actions-view");
    expect(
      within(clickActions).getByRole("img", { name: /gear/ }),
    ).toBeInTheDocument();
    expect(
      within(clickActions).getByRole("img", { name: /eye_crossed_out/ }),
    ).toBeInTheDocument();
  });

  it("should show legend percentages next to full titles and instantly toggle the total (metabase#48207)", async () => {
    await setupAdhocQuestion({
      stage: COUNT_BY_CATEGORY_STAGE,
      settings: { "pie.percent_visibility": "off" },
      getDataset: (body) =>
        isCountByCategoryQuery(body)
          ? createDataset(
              [CATEGORY_COLUMN, COUNT_COLUMN],
              COUNT_BY_CATEGORY_ROWS,
            )
          : null,
    });
    await getChart();
    expect(
      within(getLegend()).getByTestId("legend-item-Widget"),
    ).not.toHaveTextContent("%");

    await openSettingsSidebar();
    await openSettingsTab("Display");
    await userEvent.click(
      within(getSettingsSidebar()).getByRole("radio", { name: "In legend" }),
    );

    const widgetItem = within(getLegend()).getByTestId("legend-item-Widget");
    await waitFor(() => expect(widgetItem).toHaveTextContent("27.0%"));
    // the title keeps its own element, apart from the percentage
    expect(within(widgetItem).getByText("Widget")).toHaveTextContent(
      /^Widget$/,
    );
    expect(within(widgetItem).getByText("27.0%")).toBeInTheDocument();

    const showTotal = within(getSettingsSidebar()).getByRole("switch", {
      name: "Show total",
    });
    expect(
      within(getVisualizationRoot()).getByText("Total"),
    ).toBeInTheDocument();

    await userEvent.click(showTotal);
    await waitFor(() =>
      expect(
        within(getVisualizationRoot()).queryByText("Total"),
      ).not.toBeInTheDocument(),
    );

    await userEvent.click(showTotal);
    expect(
      await within(getVisualizationRoot()).findByText("Total"),
    ).toBeInTheDocument();
  });

  it("should add new slices to the chart and keep the settings of a slice whose row is removed and then comes back", async () => {
    mockPieRowRects();
    await setupAdhocQuestion({
      stage: getLimitedStage(2),
      getDataset: getLimitedCountByCategoryDataset,
    });
    const chart = await getChart();
    await expectLegendTitles(["Gadget", "Doohickey"]);
    expect(getSectors(chart)).toHaveLength(2);

    await changeRowLimit(2, 4);
    await expectLegendTitles(["Widget", "Gadget", "Gizmo", "Doohickey"]);
    expect(getSectors(await getChart())).toHaveLength(4);

    await openSettingsSidebar();
    // the color of Widget, the first slice
    await userEvent.click(
      within(getSettingsSidebar()).getByLabelText("#F2A86F"),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByLabelText("#509EE3"),
    );
    await renamePieRow("Widget", "Woooget");
    expect(getPieRowTitles()).toEqual([
      "Woooget",
      "Gadget",
      "Gizmo",
      "Doohickey",
    ]);
    await dragPieRow({ from: 0, to: 2 });

    await expectLegendTitles(["Gadget", "Gizmo", "Woooget", "Doohickey"]);
    getSectorWithFill(await getChart(), "#509EE3");

    await changeRowLimit(4, 2);
    await expectLegendTitles(["Gadget", "Doohickey"]);

    await openSettingsSidebar();
    expect(getPieRowTitles()).toEqual(["Gadget", "Doohickey"]);
    await renamePieRow("Gadget", "Katget");
    await dragPieRow({ from: 0, to: 1 });
    await expectLegendTitles(["Doohickey", "Katget"]);

    await changeRowLimit(2, 4);
    await expectLegendTitles(["Doohickey", "Katget", "Gizmo", "Woooget"]);
    getSectorWithFill(await getChart(), "#509EE3");
  });

  it("should allow the user to edit rings", async () => {
    await setupAdhocQuestion({
      stage: THREE_RING_STAGE,
      settings: { "pie.slice_threshold": 0 },
      getDataset: getThreeRingDataset,
    });
    const chart = await getChart();
    await waitFor(() => expect(getSectors(chart)).toHaveLength(5 + 25 + 100));
    await expectLegendItems(YEARS);

    await openSettingsSidebar();
    // the first picker is the measure, the others are the rings
    const getRingPickers = () =>
      within(getSettingsSidebar())
        .getAllByTestId("chartsettings-field-picker")
        .slice(1);
    expect(getRingPickers()).toHaveLength(3);

    // remove the outer ring, Product → Category
    await userEvent.click(
      within(getRingPickers()[2]).getByLabelText("close icon"),
    );
    await waitFor(() => expect(getSectors(chart)).toHaveLength(5 + 25));
    await expectLegendItems(YEARS);
    expect(getSectorLabels(chart)).toContain("Organic");
    expect(getSectorLabels(chart)).not.toContain("Gizmo");

    // change the outer ring from User → Source to Product → Category
    await userEvent.click(within(getRingPickers()[1]).getByRole("textbox"));
    await userEvent.click(
      await screen.findByRole("option", { name: "Product → Category" }),
    );
    await waitFor(() => expect(getSectors(chart)).toHaveLength(5 + 20));
    await expectLegendItems(YEARS);
    expect(getSectorLabels(chart)).toContain("Gizmo");
    expect(getSectorLabels(chart)).not.toContain("Organic");

    await userEvent.click(
      within(getSettingsSidebar()).getByRole("button", { name: "Add Ring" }),
    );
    await userEvent.click(
      await screen.findByRole("option", { name: "User → Source" }),
    );
    await waitFor(() => expect(getSectors(chart)).toHaveLength(5 + 20 + 100));
    await expectLegendItems(YEARS);
    expect(getSectorLabels(chart)).toContain("Organic");
  });

  describe.each([false, true])(
    "hovering slices (development mode: %s)",
    (isDevelopmentMode) => {
      it("should show tooltips with values and percentages of the slices of both rings", async () => {
        await setupAdhocQuestion({
          stage: TWO_RING_STAGE,
          getDataset: getTwoRingDataset,
          tokenFeatures: { development_mode: isDevelopmentMode },
        });
        const chart = await getChart();
        await waitFor(() => expect(getSectors(chart)).toHaveLength(7 + 28));
        await expectLegendItems(DAYS);
        expect(screen.queryAllByTestId("development-watermark")).toHaveLength(
          isDevelopmentMode ? 1 : 0,
        );

        // the last day, so a tooltip of the first slice cannot pass
        hoverChartElement(chart, getSectorWithLabel(chart, "Saturday"));
        await expectTooltipHeader("Created At: Day of week");
        let tooltip = await getTooltip();
        const dayRows = [
          ["#51528D", "Saturday", "2,661", "14.18 %"],
          ["#ED8535", "Thursday", "2,646", "14.10 %"],
          ["#E75454", "Tuesday", "2,590", "13.81 %"],
          ["#689636", "Sunday", "2,678", "14.28 %"],
          ["#8A5EB0", "Monday", "2,719", "14.49 %"],
          ["#69C8C8", "Friday", "2,690", "14.34 %"],
          ["#F7C41F", "Wednesday", "2,776", "14.80 %"],
        ];
        for (const [color, name, value, secondaryValue] of dayRows) {
          assertTooltipRow(tooltip, { color, name, value, secondaryValue });
        }

        hoverChartElement(
          chart,
          getOuterSector(chart, DAYS, "Wednesday", "Doohickey"),
        );
        await expectTooltipHeader("Wednesday");
        tooltip = await getTooltip();
        const categoryRows = [
          ["Doohickey", "603", "21.72 %"],
          ["Gadget", "745", "26.84 %"],
          ["Gizmo", "666", "23.99 %"],
          ["Widget", "762", "27.45 %"],
        ];
        for (const [name, value, secondaryValue] of categoryRows) {
          assertTooltipRow(tooltip, { name, value, secondaryValue });
        }
      });
    },
  );

  it("should group the slices under the minimum percentage into an Other slice", async () => {
    await setupAdhocQuestion({
      stage: THREE_RING_STAGE,
      settings: {
        "pie.slice_threshold": 20.6,
        "pie.percent_visibility": "inside",
        "pie.show_labels": false,
      },
      getDataset: getThreeRingDataset,
    });
    const chart = await getChart();
    await waitFor(() => expect(getSectorLabels(chart)).toContain("79%"));

    // the Other slice of 2027
    hoverChartElement(chart, getSectorWithLabel(chart, "79%"));
    await expectTooltipHeader("2027");
    const tooltip = await getTooltip();
    const rows = [
      ["Affiliate", "1,046", "22.68 %"],
      ["Google", "1,195", "25.92 %"],
      ["Organic", "1,180", "25.59 %"],
      ["Twitter", "1,190", "25.81 %"],
      ["Total", "4,611", "100 %"],
    ];
    for (const [name, value, secondaryValue] of rows) {
      assertTooltipRow(tooltip, { name, value, secondaryValue });
    }
  });

  it("should handle datasets with all negative values correctly (metabase#50692)", async () => {
    await setupAdhocQuestion({
      nativeQuery: NEGATIVE_VALUES_QUERY,
      settings: { "pie.show_labels": true },
      getDataset: (body) =>
        getIn(body, ["stages", 0, "native"]) === NEGATIVE_VALUES_QUERY
          ? createDataset(
              [
                createNativeColumn("X", "type/Text"),
                createNativeColumn("Y", "type/Integer"),
              ],
              [
                ["foo", -100],
                ["bar", -100],
                ["baz", -200],
                ["qux", -200],
              ],
            )
          : null,
    });
    const chart = await getChart();
    // percentages are positive
    const fooItem = await within(getLegend()).findByTestId("legend-item-foo");
    expect(await within(fooItem).findByText("16.7%")).toBeInTheDocument();
    // the total is negative
    expect(within(chart).getByText("-600")).toBeInTheDocument();

    hoverChartElement(chart, getSectorWithLabel(chart, "qux"));
    await expectTooltipHeader("X");
    const tooltip = await getTooltip();
    const rows = [
      ["foo", "-100", "16.67 %"],
      ["bar", "-100", "16.67 %"],
      ["baz", "-200", "33.33 %"],
      ["qux", "-200", "33.33 %"],
    ];
    for (const [name, value, secondaryValue] of rows) {
      assertTooltipRow(tooltip, { name, value, secondaryValue });
    }
    assertTooltipRow(within(tooltip).getByTestId("echarts-tooltip-footer"), {
      name: "Total",
      value: "-600",
      secondaryValue: "100 %",
    });
  });

  it("should format the slice names in the chart settings (metabase#21504)", async () => {
    await setupAdhocQuestion({
      stage: MONTHLY_STAGE,
      getDataset: (body) =>
        isCountByMonthQuery(body)
          ? createDataset(
              [createCreatedAtColumn("month"), COUNT_COLUMN],
              [
                ["2027-11-01T00:00:00Z", 520],
                ["2027-12-01T00:00:00Z", 540],
                ["2028-01-01T00:00:00Z", 510],
                ["2028-02-01T00:00:00Z", 530],
              ],
            )
          : null,
    });
    await getChart();
    await openSettingsSidebar();

    expect(
      within(getSettingsSidebar()).getByTestId("draggable-item-January 2028"),
    ).toBeInTheDocument();
    expect(
      within(getSettingsSidebar()).queryByText(/2028-01-01/),
    ).not.toBeInTheDocument();
  });

  it("should show an empty state that opens the summarize sidebar", async () => {
    await setupAdhocQuestion({
      stage: { source: { type: "table", id: PRODUCTS_ID } },
      getDataset: (body) => {
        if (isRawProductsQuery(body)) {
          const cols = createProductsTableDatasetColumns();
          return createDataset(cols, [
            cols.map((col) => (col.name === "CATEGORY" ? "Gizmo" : 1)),
            cols.map((col) => (col.name === "CATEGORY" ? "Widget" : 2)),
          ]);
        }
        if (isCountByRatingQuery(body)) {
          return createDataset(
            [RATING_COLUMN, COUNT_COLUMN],
            [
              [3, 50],
              [4, 120],
              [5, 30],
            ],
          );
        }
        return null;
      },
    });

    expect(
      await screen.findByAltText("pie chart example illustration"),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByLabelText("Open summarize sidebar"));

    const fieldList = await screen.findByTestId("summary-field-list");
    const callCount = getQueryCalls().length;
    await userEvent.click(
      within(fieldList).getByRole("button", { name: "Rating" }),
    );
    await waitFor(() => expect(getQueryCalls()).toHaveLength(callCount + 1));
    expect(
      isCountByRatingQuery(getRequestBody(getQueryCalls()[callCount])),
    ).toBe(true);

    const chart = await getChart();
    await waitFor(() => expect(getSectors(chart)).toHaveLength(3));
    expect(within(chart).getByText("200")).toBeInTheDocument();
    expect(within(chart).getByText("Total")).toBeInTheDocument();
  });

  describe("instance colors with overrides", () => {
    afterEach(() => {
      mutateColors({});
    });

    it("should render a pie chart and its settings when an accent color has an override", async () => {
      await setupAdhocQuestion({
        stage: COUNT_BY_CATEGORY_STAGE,
        getDataset: (body) =>
          isCountByCategoryQuery(body)
            ? createDataset(
                [CATEGORY_COLUMN, COUNT_COLUMN],
                COUNT_BY_CATEGORY_ROWS,
              )
            : null,
        tokenFeatures: { whitelabel: true },
        instanceSettings: {
          "application-colors": { "accent0-light": "#98b4ce" },
        },
        hasEnterprisePlugins: true,
      });
      // as the app does on start, which applies the instance colors
      act(() => PLUGIN_APP_INIT_FUNCTIONS.forEach((init) => init()));

      const chart = await getChart();
      await waitFor(() => expect(getSectors(chart)).toHaveLength(4));
      expect(within(chart).getByText("200")).toBeInTheDocument();

      await openSettingsSidebar();
      expect(
        within(getSettingsSidebar()).getByTestId("draggable-item-Gizmo"),
      ).toBeInTheDocument();
    });
  });
});
