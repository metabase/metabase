import { act, fireEvent, within } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import {
  setupTableQueryMetadataEndpoint,
  setupTableQueryMetadataEndpointError,
} from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import {
  AFTER_RULE,
  BEFORE_RULE,
  createRequiredFilterRule,
} from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import type { Measure, Table } from "metabase-types/api";
import { createMockMeasure } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  ORDERS_METRIC,
  cleanupPage,
  click,
  getDatasetRequests,
  getMetricControls,
  metricsState,
  reloadPage,
  settle,
  setup,
  timeDimension,
} from "./setup";

jest.unmock("@uiw/react-codemirror");
jest.mock("metabase/visualizations/components/Visualization", () => ({
  __esModule: true,
  default: jest.requireActual("./setup").MockVisualization,
}));

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

const DIMENSION_ID = "measure-created-at";
const OLD_ID = 100;
const NEW_ID = 101;

const DEFAULT_FILTER = [
  "time-interval",
  expect.anything(),
  ["dimension", expect.anything(), DIMENSION_ID],
  -30,
  "day",
];

const RULE = createRequiredFilterRule({
  tableId: ORDERS_ID,
  fieldId: ORDERS.CREATED_AT,
});

function createCountDefinition() {
  const provider = Lib.metadataProvider(
    SAMPLE_DB_ID,
    createMockMetadata({ databases: [createSampleDatabase()] }),
  );
  return Lib.toJsQuery(
    Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    }),
  );
}

function createOrdersMeasure(
  id: number,
  createdAt: string,
  table: Table,
  { sourceFieldId }: { sourceFieldId?: number } = {},
): Measure {
  return createMockMeasure({
    id,
    name: `Measure ${id}`,
    table_id: ORDERS_ID,
    created_at: createdAt,
    definition: createCountDefinition(),
    table: { ...table, fields: undefined },
    dimensions: [
      timeDimension(
        DIMENSION_ID,
        "CREATED_AT",
        "Created At",
        ORDERS.CREATED_AT,
        { default_temporal_unit: "month" },
      ),
    ],
    dimension_mappings: [
      {
        table_id: ORDERS_ID,
        dimension_id: DIMENSION_ID,
        target: [
          "field",
          sourceFieldId ? { "source-field": sourceFieldId } : {},
          ORDERS.CREATED_AT,
        ],
      },
    ],
  });
}

type SetupPageOpts = {
  measureIds?: number[];
  isExpression?: boolean;
  withMetric?: boolean;
  /** The rule of the Orders Table, or nothing for a Table with no rule. */
  rule?: Partial<Table>;
  /** The Table that `query_metadata` returns. */
  queryMetadata?: Table;
  queryMetadataFails?: boolean;
  /** Reaches the Created At field of the newer Measure over this foreign key. */
  sourceFieldId?: number;
  breakout?: string;
};

function setupPage({
  measureIds = [NEW_ID],
  isExpression = false,
  withMetric = false,
  rule = RULE,
  queryMetadata,
  queryMetadataFails = false,
  sourceFieldId,
  breakout,
}: SetupPageOpts = {}) {
  const table = createOrdersTable(rule);
  if (queryMetadataFails) {
    setupTableQueryMetadataEndpointError(ORDERS_ID);
  } else {
    setupTableQueryMetadataEndpoint(queryMetadata ?? table);
  }
  const measures = [
    createOrdersMeasure(OLD_ID, BEFORE_RULE, table),
    createOrdersMeasure(NEW_ID, AFTER_RULE, table, { sourceFieldId }),
  ];

  const sources = measureIds.map((id) => ({
    type: "measure" as const,
    id,
    breakout,
  }));
  const state = metricsState(
    isExpression
      ? [
          {
            type: "expression",
            id: "expression:1",
            name: "Difference",
            tokens: measureIds.flatMap((id, index) => [
              ...(index > 0
                ? [{ type: "operator" as const, op: "-" as const }]
                : []),
              { type: "metric" as const, sourceId: `measure:${id}` },
            ]),
          },
        ]
      : [
          ...(withMetric
            ? [{ type: "metric" as const, id: ORDERS_METRIC.id }]
            : []),
          ...sources,
        ],
  );

  return setup({ state, measures });
}

const sentFilters = () =>
  getDatasetRequests().map(({ definition }) =>
    (definition.filters ?? []).map(({ filter }) => filter),
  );

const getFilterPills = () =>
  screen.queryAllByTestId("metrics-viewer-filter-pill");

const getRequiredFilterPills = () =>
  screen.queryAllByTestId("metrics-viewer-required-filter-pill");

const queryPrompts = () =>
  screen.queryAllByTestId("metrics-viewer-required-filter-prompt");

const findPrompt = () =>
  screen.findByTestId("metrics-viewer-required-filter-prompt");

async function findChart() {
  return screen.findByTestId("visualization-root");
}

const countQueryMetadataRequests = () =>
  fetchMock.callHistory.calls(`path:/api/table/${ORDERS_ID}/query_metadata`)
    .length;

/** Picks "Previous 30 days" in an open date filter picker. */
async function pickPrevious30Days() {
  await click(await screen.findByRole("button", { name: "Previous 30 days" }));
}

async function removeFilterPill() {
  await click(
    within(getFilterPills()[0]).getByRole("button", { name: "Remove" }),
  );
}

async function navigate(
  direction: "back" | "forward",
  page: { router: { back(): void; forward(): void } },
) {
  act(() => page.router[direction]());
  await settle();
}

describe("MetricsViewerPage > required filter", () => {
  afterEach(async () => {
    await cleanupPage();
  });

  it("sends a Measure that is older than the rule with no filter", async () => {
    setupPage({ measureIds: [OLD_ID] });
    await findChart();

    expect(sentFilters().length).toBeGreaterThan(0);
    expect(sentFilters().flat()).toEqual([]);
    expect(getFilterPills()).toHaveLength(0);
    expect(queryPrompts()).toHaveLength(0);
  });

  it("adds the default value to a newer Measure, and no segment", async () => {
    setupPage();
    await findChart();

    expect(sentFilters().length).toBeGreaterThan(0);
    for (const filters of sentFilters()) {
      expect(filters).toEqual([DEFAULT_FILTER]);
    }
    expect(getFilterPills()).toHaveLength(1);
    expect(queryPrompts()).toHaveLength(0);
  });

  it("asks for a filter when the rule has no default value, and opens the picker from the top-left required filter pill", async () => {
    setupPage({ rule: { ...RULE, required_filter_default: null } });

    const prompt = await findPrompt();
    expect(prompt).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(getDatasetRequests()).toHaveLength(0);
    expect(screen.queryByTestId("visualization-root")).not.toBeInTheDocument();

    const requiredPill = getRequiredFilterPills()[0];
    expect(requiredPill).toHaveTextContent("Created At (required)");
    expect(requiredPill).toHaveAttribute("aria-expanded", "false");

    await click(within(prompt).getByRole("button", { name: "Created At" }));
    expect(requiredPill).toHaveAttribute("aria-expanded", "true");
    await pickPrevious30Days();

    await findChart();
    expect(sentFilters()).toContainEqual([DEFAULT_FILTER]);
    expect(queryPrompts()).toHaveLength(0);
    expect(getRequiredFilterPills()).toHaveLength(0);
    expect(getFilterPills()).toHaveLength(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "metrics_viewer_filter_added",
      triggered_from: "metric_filter",
    });
  });

  it("adds the required filter directly from the top-left required filter pill", async () => {
    setupPage({ rule: { ...RULE, required_filter_default: null } });

    await findPrompt();
    const requiredPill = getRequiredFilterPills()[0];
    expect(requiredPill).toHaveTextContent("Created At (required)");

    await click(requiredPill);
    await pickPrevious30Days();

    await findChart();
    expect(sentFilters()).toContainEqual([DEFAULT_FILTER]);
    expect(queryPrompts()).toHaveLength(0);
    expect(getRequiredFilterPills()).toHaveLength(0);
    expect(getFilterPills()).toHaveLength(1);
  });

  it("hides applied filters while keeping the missing required pill visible, then shows filters when satisfied", async () => {
    const table = createOrdersTable({ ...RULE, required_filter_default: null });
    setupTableQueryMetadataEndpoint(table);
    const oldMeasure = createOrdersMeasure(OLD_ID, BEFORE_RULE, table);
    const newMeasure = createOrdersMeasure(NEW_ID, AFTER_RULE, table);
    const state = metricsState([
      {
        type: "measure",
        id: OLD_ID,
        filters: [
          {
            dimensionId: DIMENSION_ID,
            value: {
              type: "relative-date",
              value: -30,
              unit: "day",
              offsetValue: null,
              offsetUnit: null,
              options: {},
            },
          },
        ],
      },
      { type: "measure", id: NEW_ID },
    ]);

    setup({ state, measures: [oldMeasure, newMeasure] });
    await findPrompt();

    expect(getFilterPills()).toHaveLength(1);
    expect(getRequiredFilterPills()).toHaveLength(1);

    await click(screen.getByRole("button", { name: "Hide filters" }));
    expect(getFilterPills()).toHaveLength(0);
    expect(getRequiredFilterPills()).toHaveLength(1);

    await click(getRequiredFilterPills()[0]);
    await pickPrevious30Days();

    await waitFor(() => expect(getFilterPills()).toHaveLength(2));
    expect(getRequiredFilterPills()).toHaveLength(0);
  });

  it("closes an open required-filter picker when navigating through browser history", async () => {
    const page = setupPage({
      rule: { ...RULE, required_filter_default: null },
    });
    await findPrompt();

    await click(getRequiredFilterPills()[0]);
    await pickPrevious30Days();
    await findChart();

    await navigate("back", page);
    await findPrompt();
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "false",
    );

    await click(getRequiredFilterPills()[0]);
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "true",
    );

    await navigate("forward", page);
    await findChart();
    await navigate("back", page);
    await findPrompt();
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "false",
    );
  });

  it("locks the sole required filter pill so it cannot be removed", async () => {
    setupPage();
    await findChart();

    expect(getFilterPills()).toHaveLength(1);
    expect(
      within(getFilterPills()[0]).queryByRole("button", { name: "Remove" }),
    ).not.toBeInTheDocument();
  });

  it("allows removing a filter on an older exempt Measure", async () => {
    const table = createOrdersTable(RULE);
    setupTableQueryMetadataEndpoint(table);
    const oldMeasure = createOrdersMeasure(OLD_ID, BEFORE_RULE, table);
    const state = metricsState([
      {
        type: "measure",
        id: OLD_ID,
        filters: [
          {
            dimensionId: DIMENSION_ID,
            value: {
              type: "relative-date",
              value: -30,
              unit: "day",
              offsetValue: null,
              offsetUnit: null,
              options: {},
            },
          },
        ],
      },
    ]);

    setup({ state, measures: [oldMeasure] });
    await findChart();

    expect(getFilterPills()).toHaveLength(1);
    await removeFilterPill();

    await waitFor(() => expect(getFilterPills()).toHaveLength(0));
    expect(queryPrompts()).toHaveLength(0);
  });

  it("allows removing one of two filters on the required field and locks the last one", async () => {
    const table = createOrdersTable(RULE);
    setupTableQueryMetadataEndpoint(table);
    const newMeasure = createOrdersMeasure(NEW_ID, AFTER_RULE, table);
    const state = metricsState([
      {
        type: "measure",
        id: NEW_ID,
        filters: [
          {
            dimensionId: DIMENSION_ID,
            value: {
              type: "relative-date",
              value: -30,
              unit: "day",
              offsetValue: null,
              offsetUnit: null,
              options: {},
            },
          },
          {
            dimensionId: DIMENSION_ID,
            value: {
              type: "relative-date",
              value: -7,
              unit: "day",
              offsetValue: null,
              offsetUnit: null,
              options: {},
            },
          },
        ],
      },
    ]);

    setup({ state, measures: [newMeasure] });
    await findChart();

    expect(getFilterPills()).toHaveLength(2);
    expect(
      within(getFilterPills()[0]).getByRole("button", { name: "Remove" }),
    ).toBeInTheDocument();
    expect(
      within(getFilterPills()[1]).getByRole("button", { name: "Remove" }),
    ).toBeInTheDocument();

    await removeFilterPill();

    await waitFor(() => expect(getFilterPills()).toHaveLength(1));
    expect(
      within(getFilterPills()[0]).queryByRole("button", { name: "Remove" }),
    ).not.toBeInTheDocument();
  });

  it("navigates back to the prompt and forward to the locked filter pill in browser history", async () => {
    const page = setupPage({
      rule: { ...RULE, required_filter_default: null },
    });
    const prompt = await findPrompt();
    const hashWithoutFilter = page.router.location.hash;

    await click(within(prompt).getByRole("button", { name: "Created At" }));
    await pickPrevious30Days();
    await findChart();
    const hashWithFilter = page.router.location.hash;
    expect(getFilterPills()).toHaveLength(1);
    expect(
      within(getFilterPills()[0]).queryByRole("button", { name: "Remove" }),
    ).not.toBeInTheDocument();

    await navigate("back", page);
    expect(await findPrompt()).toBeInTheDocument();
    expect(getFilterPills()).toHaveLength(0);
    expect(page.router.location.hash).toBe(hashWithoutFilter);

    await navigate("forward", page);
    await findChart();
    expect(getFilterPills()).toHaveLength(1);
    expect(page.router.location.hash).toBe(hashWithFilter);
  });

  it("keeps a changed default value, with no second filter after reload", async () => {
    const page = setupPage();
    await findChart();

    await click(getFilterPills()[0]);
    const popover = await screen.findByRole("dialog");
    fireEvent.change(within(popover).getByLabelText("Interval"), {
      target: { value: "7" },
    });
    await click(within(popover).getByRole("button", { name: "Update filter" }));

    const changedFilter = DEFAULT_FILTER.with(3, -7);
    await waitFor(() => expect(sentFilters()).toContainEqual([changedFilter]));

    fetchMock.callHistory.clear();
    await reloadPage(page);
    await findChart();
    expect(getFilterPills()).toHaveLength(1);
    await waitFor(() => expect(sentFilters().at(-1)).toEqual([changedFilter]));
    for (const filters of sentFilters()) {
      expect(filters).toHaveLength(1);
    }
  });

  it("adds the default only to the newer Measure of an expression", async () => {
    setupPage({ measureIds: [OLD_ID, NEW_ID], isExpression: true });
    await findChart();

    const [{ definition }] = getDatasetRequests();
    expect(definition.filters).toEqual([
      { "lib/uuid": "leaf-2", filter: DEFAULT_FILTER },
    ]);
    expect(queryPrompts()).toHaveLength(0);
  });

  it("sends no expression with a Measure that needs a filter, and names that Measure", async () => {
    setupPage({
      measureIds: [OLD_ID, NEW_ID],
      isExpression: true,
      rule: { ...RULE, required_filter_default: null },
    });

    expect(await findPrompt()).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(queryPrompts()).toHaveLength(1);
    expect(getRequiredFilterPills()).toHaveLength(1);
    expect(getRequiredFilterPills()[0]).toHaveTextContent(
      "Measure 101, Created At (required)",
    );
    expect(getDatasetRequests()).toHaveLength(0);
  });

  it("shows the chart of another source above which it asks for the filter", async () => {
    setupPage({
      withMetric: true,
      rule: { ...RULE, required_filter_default: null },
    });

    await findChart();
    expect(await findPrompt()).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(
      getDatasetRequests().map(({ definition }) => definition.expression),
    ).toEqual([["metric", expect.anything(), ORDERS_METRIC.id]]);
  });

  it("takes a filter on the required column from the control under the chart and hides Clear", async () => {
    setupPage({ rule: { ...RULE, required_filter_default: null } });
    await findPrompt();

    await click(
      within(getMetricControls()).getByRole("button", { name: /All time/ }),
    );
    await pickPrevious30Days();

    await findChart();
    expect(sentFilters()).toContainEqual([DEFAULT_FILTER]);
    expect(queryPrompts()).toHaveLength(0);

    await click(
      within(getMetricControls()).getByRole("button", {
        name: /Previous 30 days/,
      }),
    );
    const popover = await screen.findByRole("dialog");
    expect(
      within(popover).queryByRole("button", { name: "Clear" }),
    ).not.toBeInTheDocument();
  });

  it("keeps Clear available on the bottom control when a top filter pill already satisfies the rule", async () => {
    setupPage();
    await findChart();

    await click(
      within(getMetricControls()).getByRole("button", { name: /All time/ }),
    );
    await pickPrevious30Days();

    await click(
      within(getMetricControls()).getByRole("button", {
        name: /Previous 30 days/,
      }),
    );
    const popover = await screen.findByRole("dialog");
    await click(within(popover).getByRole("button", { name: "Clear" }));

    expect(
      within(getMetricControls()).getByRole("button", { name: /All time/ }),
    ).toBeInTheDocument();
  });

  it("hides Clear on the bottom control when a mixed expression depends on it", async () => {
    setupPage({
      measureIds: [OLD_ID, NEW_ID],
      isExpression: true,
      rule: { ...RULE, required_filter_default: null },
    });
    await findPrompt();

    await click(
      within(getMetricControls()).getByRole("button", { name: /All time/ }),
    );
    await pickPrevious30Days();

    await findChart();
    expect(queryPrompts()).toHaveLength(0);

    await click(
      within(getMetricControls()).getByRole("button", {
        name: /Previous 30 days/,
      }),
    );
    const popover = await screen.findByRole("dialog");
    expect(
      within(popover).queryByRole("button", { name: "Clear" }),
    ).not.toBeInTheDocument();
  });

  it("requests no breakout values for a Measure that needs a filter", async () => {
    setupPage({
      rule: { ...RULE, required_filter_default: null },
      breakout: DIMENSION_ID,
    });
    await findPrompt();
    await settle();

    expect(fetchMock.callHistory.calls("metric-breakout-values")).toHaveLength(
      0,
    );
  });

  it("names the column in plain text when no dimension of the Measure is that column", async () => {
    setupPage({
      rule: { ...RULE, required_filter_default: null },
      sourceFieldId: ORDERS.PRODUCT_ID,
    });

    const prompt = await findPrompt();

    expect(prompt).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(within(prompt).queryByRole("button")).not.toBeInTheDocument();
    expect(getRequiredFilterPills()).toHaveLength(0);
  });

  it("does not request the Table metadata for a Table with no rule", async () => {
    setupPage({ rule: {} });
    await findChart();

    expect(countQueryMetadataRequests()).toBe(0);
  });

  it("sends the query and shows the server error when the person cannot see the required field", async () => {
    const table = createOrdersTable(RULE);
    const message =
      "Queries on Orders need a filter on a column you cannot access.";
    const page = setupPage({
      queryMetadata: {
        ...table,
        fields: table.fields?.filter(({ id }) => id !== ORDERS.CREATED_AT),
      },
    });
    fetchMock.modifyRoute("metric-dataset", {
      response: { status: 400, body: { message } },
    });

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(sentFilters().flat()).toEqual([]);
    expect(queryPrompts()).toHaveLength(0);
    page.unsubscribe();
  });

  it("loads the Measure when the Table metadata request fails", async () => {
    setupPage({ queryMetadataFails: true });
    await findChart();

    expect(countQueryMetadataRequests()).toBeGreaterThan(0);
    expect(sentFilters().length).toBeGreaterThan(0);
  });
});
