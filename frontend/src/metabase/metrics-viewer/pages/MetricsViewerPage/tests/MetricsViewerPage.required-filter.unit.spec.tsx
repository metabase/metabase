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
import type { FieldId, Measure, Table } from "metabase-types/api";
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
  getLegendColors,
  getMetricControls,
  metricsState,
  numberDimension,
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
const QUANTITY_DIMENSION_ID = "measure-quantity";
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

const NO_DEFAULT_RULE: Partial<Table> = {
  ...RULE,
  required_filter_default: null,
};

const relativeDateFilter = (days: number) => ({
  dimensionId: DIMENSION_ID,
  value: {
    type: "relative-date" as const,
    value: days,
    unit: "day" as const,
    offsetValue: null,
    offsetUnit: null,
    options: {},
  },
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
  {
    sourceFieldId,
    withQuantityDimension = false,
  }: { sourceFieldId?: FieldId; withQuantityDimension?: boolean } = {},
): Measure {
  const dimensionMappings: NonNullable<Measure["dimension_mappings"]> = [
    {
      table_id: ORDERS_ID,
      dimension_id: DIMENSION_ID,
      target: [
        "field",
        sourceFieldId ? { "source-field": sourceFieldId } : {},
        ORDERS.CREATED_AT,
      ],
    },
  ];
  if (withQuantityDimension) {
    dimensionMappings.push({
      table_id: ORDERS_ID,
      dimension_id: QUANTITY_DIMENSION_ID,
      target: ["field", {}, ORDERS.QUANTITY],
    });
  }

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
      ...(withQuantityDimension
        ? [
            numberDimension(
              QUANTITY_DIMENSION_ID,
              "QUANTITY",
              "Quantity",
              "type/Quantity",
              ORDERS.QUANTITY,
            ),
          ]
        : []),
    ],
    dimension_mappings: dimensionMappings,
  });
}

type SetupOpts = {
  measureIds?: number[];
  isExpression?: boolean;
  withMetric?: boolean;
  /** The rule of the Orders Table, or nothing for a Table with no rule. */
  rule?: Partial<Table>;
  /** The Table that `query_metadata` returns. */
  queryMetadata?: Table;
  queryMetadataFails?: boolean;
  /** Reaches the Created At field of the newer Measure over this foreign key. */
  sourceFieldId?: FieldId;
  withQuantityDimension?: boolean;
  breakout?: string;
  filtersByMeasureId?: Record<number, ReturnType<typeof relativeDateFilter>[]>;
  dimensionBreakouts?: ReturnType<typeof metricsState>["dimensionBreakouts"];
  selectedDimensionBreakoutId?: string | null;
};

function setupPage({
  measureIds = [NEW_ID],
  isExpression = false,
  withMetric = false,
  rule = RULE,
  queryMetadata,
  queryMetadataFails = false,
  sourceFieldId,
  withQuantityDimension = false,
  breakout,
  filtersByMeasureId = {},
  dimensionBreakouts,
  selectedDimensionBreakoutId,
}: SetupOpts = {}) {
  const table = createOrdersTable(rule);
  if (queryMetadataFails) {
    setupTableQueryMetadataEndpointError(ORDERS_ID);
  } else {
    setupTableQueryMetadataEndpoint(queryMetadata ?? table);
  }
  const measures = [
    createOrdersMeasure(OLD_ID, BEFORE_RULE, table, { withQuantityDimension }),
    createOrdersMeasure(NEW_ID, AFTER_RULE, table, {
      sourceFieldId,
      withQuantityDimension,
    }),
  ];

  const sources = measureIds.map((id) => ({
    type: "measure" as const,
    id,
    breakout,
    filters: filtersByMeasureId[id],
  }));
  const state = {
    ...metricsState(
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
                {
                  type: "metric" as const,
                  sourceId: `measure:${id}`,
                  filters: filtersByMeasureId[id],
                },
              ]),
            },
          ]
        : [
            ...(withMetric
              ? [{ type: "metric" as const, id: ORDERS_METRIC.id }]
              : []),
            ...sources,
          ],
    ),
    ...(dimensionBreakouts ? { dimensionBreakouts } : {}),
    ...(selectedDimensionBreakoutId !== undefined
      ? { selectedDimensionBreakoutId }
      : {}),
  };

  return setup({ state, measures });
}

const sentFilters = () =>
  getDatasetRequests().map(({ definition }) =>
    (definition.filters ?? []).map(({ filter }) => filter),
  );

const getBreakoutValuesRequests = (): unknown[] =>
  fetchMock.callHistory
    .calls("metric-breakout-values")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getFilterPills = () =>
  screen.queryAllByTestId("metrics-viewer-filter-pill");

const getRequiredFilterPills = () =>
  screen.queryAllByTestId("metrics-viewer-required-filter-pill");

const queryRemoveButton = (pill: HTMLElement) =>
  within(pill).queryByRole("button", { name: "Remove" });

const queryPrompts = () =>
  screen.queryAllByTestId("metrics-viewer-required-filter-prompt");

const findPrompt = () =>
  screen.findByTestId("metrics-viewer-required-filter-prompt");

const findChart = () => screen.findByTestId("visualization-root");

const countQueryMetadataRequests = () =>
  fetchMock.callHistory.calls(`path:/api/table/${ORDERS_ID}/query_metadata`)
    .length;

async function pickPrevious30Days() {
  await click(await screen.findByRole("button", { name: "Previous 30 days" }));
}

async function applyAndReopenBottomFilter() {
  await click(
    within(getMetricControls()).getByRole("button", { name: /All time/ }),
  );
  await pickPrevious30Days();
  await findChart();
  await click(
    within(getMetricControls()).getByRole("button", {
      name: /Previous 30 days/,
    }),
  );
  return screen.findByRole("dialog");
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

  it("adds the default value to a newer Measure (no segment) and locks the pill", async () => {
    setupPage();
    await findChart();

    expect(sentFilters().length).toBeGreaterThan(0);
    for (const filters of sentFilters()) {
      expect(filters).toEqual([DEFAULT_FILTER]);
    }
    expect(getFilterPills()).toHaveLength(1);
    expect(queryRemoveButton(getFilterPills()[0])).not.toBeInTheDocument();
    expect(queryPrompts()).toHaveLength(0);
  });

  it("blocks queries and breakout values when no default exists, and opens the picker from the top-left required pill", async () => {
    setupPage({ rule: NO_DEFAULT_RULE, breakout: DIMENSION_ID });

    const prompt = await findPrompt();
    await settle();
    expect(prompt).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(getDatasetRequests()).toHaveLength(0);
    expect(fetchMock.callHistory.calls("metric-breakout-values")).toHaveLength(
      0,
    );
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
    setupPage({ rule: NO_DEFAULT_RULE });

    await findPrompt();
    await click(getRequiredFilterPills()[0]);
    await pickPrevious30Days();

    await findChart();
    expect(sentFilters()).toContainEqual([DEFAULT_FILTER]);
    expect(queryPrompts()).toHaveLength(0);
    expect(getRequiredFilterPills()).toHaveLength(0);
    expect(getFilterPills()).toHaveLength(1);
  });

  it("hides applied filters while keeping the missing required pill visible, then shows filters when satisfied", async () => {
    setupPage({
      measureIds: [OLD_ID, NEW_ID],
      rule: NO_DEFAULT_RULE,
      filtersByMeasureId: { [OLD_ID]: [relativeDateFilter(-30)] },
    });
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

  it("allows removing a filter on an older exempt Measure", async () => {
    setupPage({
      measureIds: [OLD_ID],
      filtersByMeasureId: { [OLD_ID]: [relativeDateFilter(-30)] },
    });
    await findChart();

    await click(
      within(getFilterPills()[0]).getByRole("button", { name: "Remove" }),
    );
    await waitFor(() => expect(getFilterPills()).toHaveLength(0));
    expect(queryPrompts()).toHaveLength(0);
  });

  it("allows removing one of two filters on the required field and locks the last one", async () => {
    setupPage({
      filtersByMeasureId: {
        [NEW_ID]: [relativeDateFilter(-30), relativeDateFilter(-7)],
      },
    });
    await findChart();

    expect(getFilterPills()).toHaveLength(2);
    expect(queryRemoveButton(getFilterPills()[0])).toBeInTheDocument();
    expect(queryRemoveButton(getFilterPills()[1])).toBeInTheDocument();

    await click(
      within(getFilterPills()[0]).getByRole("button", { name: "Remove" }),
    );
    await waitFor(() => expect(getFilterPills()).toHaveLength(1));
    expect(queryRemoveButton(getFilterPills()[0])).not.toBeInTheDocument();
  });

  it("navigates back and forward in browser history and closes an open required-filter picker", async () => {
    const page = setupPage({ rule: NO_DEFAULT_RULE });
    const prompt = await findPrompt();
    const hashWithoutFilter = page.router.location.hash;

    await click(within(prompt).getByRole("button", { name: "Created At" }));
    await pickPrevious30Days();
    await findChart();
    const hashWithFilter = page.router.location.hash;
    expect(queryRemoveButton(getFilterPills()[0])).not.toBeInTheDocument();

    await navigate("back", page);
    expect(await findPrompt()).toBeInTheDocument();
    expect(getFilterPills()).toHaveLength(0);
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "false",
    );
    expect(page.router.location.hash).toBe(hashWithoutFilter);

    await click(getRequiredFilterPills()[0]);
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "true",
    );

    await navigate("forward", page);
    await findChart();
    expect(getFilterPills()).toHaveLength(1);
    expect(page.router.location.hash).toBe(hashWithFilter);

    await navigate("back", page);
    await findPrompt();
    expect(getRequiredFilterPills()[0]).toHaveAttribute(
      "aria-expanded",
      "false",
    );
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
    await waitFor(() => expect(sentFilters()).toEqual([[changedFilter]]));
  });

  it.each([
    [
      "a standalone Measure",
      { rule: RULE, filtersByMeasureId: { [NEW_ID]: [] } },
    ],
    [
      "an expression with an emptied non-exempt Measure",
      {
        measureIds: [OLD_ID, NEW_ID],
        isExpression: true,
        rule: RULE,
        filtersByMeasureId: { [NEW_ID]: [] },
      },
    ],
  ])(
    "does not execute the starting default before restoring explicit empty filters for %s",
    async (_label, opts) => {
      setupPage(opts);

      expect(await findPrompt()).toBeInTheDocument();
      expect(getDatasetRequests()).toHaveLength(0);
    },
  );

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
      rule: NO_DEFAULT_RULE,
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
    setupPage({ withMetric: true, rule: NO_DEFAULT_RULE });

    await findChart();
    expect(await findPrompt()).toHaveTextContent(
      "Add a filter on Created At to show Measure 101",
    );
    expect(
      getDatasetRequests().map(({ definition }) => definition.expression),
    ).toEqual([["metric", expect.anything(), ORDERS_METRIC.id]]);
  });

  it.each([
    ["a standalone Measure", { rule: NO_DEFAULT_RULE }],
    [
      "a mixed expression",
      {
        measureIds: [OLD_ID, NEW_ID],
        isExpression: true,
        rule: NO_DEFAULT_RULE,
      },
    ],
  ])(
    "satisfies %s from the bottom dimension control and hides Clear",
    async (_label, opts) => {
      setupPage(opts);
      await findPrompt();

      const popover = await applyAndReopenBottomFilter();
      expect(queryPrompts()).toHaveLength(0);
      expect(
        within(popover).queryByRole("button", { name: "Clear" }),
      ).not.toBeInTheDocument();
    },
  );

  it("keeps Clear available on the bottom control when a top filter pill already satisfies the rule", async () => {
    setupPage();
    await findChart();

    const popover = await applyAndReopenBottomFilter();
    await click(within(popover).getByRole("button", { name: "Clear" }));

    expect(
      within(getMetricControls()).getByRole("button", { name: /All time/ }),
    ).toBeInTheDocument();
  });

  it("requests breakout values with the bottom filter when only the bottom control satisfies the rule", async () => {
    setupPage({
      rule: NO_DEFAULT_RULE,
      withQuantityDimension: true,
      breakout: QUANTITY_DIMENSION_ID,
    });

    await findPrompt();
    expect(getDatasetRequests()).toHaveLength(0);
    expect(getBreakoutValuesRequests()).toHaveLength(0);

    await applyAndReopenBottomFilter();
    await waitFor(() =>
      expect(getBreakoutValuesRequests().length).toBeGreaterThan(0),
    );
    expect(getBreakoutValuesRequests()).toContainEqual({
      definition: expect.objectContaining({
        filters: [expect.objectContaining({ filter: DEFAULT_FILTER })],
        projections: [
          expect.objectContaining({
            projection: [
              ["dimension", expect.anything(), QUANTITY_DIMENSION_ID],
            ],
          }),
        ],
      }),
    });
    await waitFor(() =>
      expect(Object.keys(getLegendColors()).length).toBeGreaterThan(0),
    );
  });

  it("keeps breakout and dataset requests blocked when only an unrelated bottom dimension is filtered", async () => {
    setupPage({
      rule: NO_DEFAULT_RULE,
      withQuantityDimension: true,
      breakout: QUANTITY_DIMENSION_ID,
      dimensionBreakouts: [
        {
          id: "numeric:quantity",
          type: "numeric",
          label: "Quantity",
          display: "bar",
          definitions: [{ slotIndex: 0, dimensionId: QUANTITY_DIMENSION_ID }],
          projectionConfig: {
            dimensionFilter: {
              type: "number",
              operator: ">",
              values: [1],
            },
          },
        },
      ],
      selectedDimensionBreakoutId: "numeric:quantity",
    });

    await findPrompt();
    expect(getDatasetRequests()).toHaveLength(0);
    expect(getBreakoutValuesRequests()).toHaveLength(0);
  });

  it("names the column in plain text with no top-left pill when no dimension is mapped to it", async () => {
    setupPage({ rule: NO_DEFAULT_RULE, sourceFieldId: ORDERS.PRODUCT_ID });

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
