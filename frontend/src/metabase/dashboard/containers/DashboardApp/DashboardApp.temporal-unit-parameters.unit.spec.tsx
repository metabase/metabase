import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupBookmarksEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDashboardQueryMetadataEndpoint,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import {
  setupNotificationChannelsEndpoints,
  setupSubscriptionsEndpoint,
} from "__support__/server-mocks/pulse";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForDashboardToLoad,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { DashboardApp } from "metabase/dashboard/containers/DashboardApp/DashboardApp";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  Dashboard,
  DashboardCard,
  DashboardParameterMapping,
  Parameter,
  TestQuerySpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockDataset,
  createMockParameter,
  createMockParameterMapping,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

registerVisualizations();

const DATABASE = createSampleDatabase();
const DASHBOARD_ID = 1;

const PERSONAL_COLLECTION = createMockCollection({
  id: 50,
  name: "My personal collection",
  personal_owner_id: 1,
  is_personal: true,
});

const CURRENT_USER = createMockUser({
  id: 1,
  personal_collection_id: PERSONAL_COLLECTION.id,
});

const COUNT: TestQuerySpec["stages"][0]["aggregations"] = [
  { type: "operator", operator: "count" },
];

function createOrdersCard({
  id,
  name,
  stages,
}: {
  id: number;
  name: string;
  stages: TestQuerySpec["stages"];
}) {
  return createMockCard({
    id,
    name,
    display: "scalar",
    collection_id: null,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, { stages }),
  });
}

const NO_BREAKOUT_QUESTION = createOrdersCard({
  id: 11,
  name: "No breakouts",
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: COUNT,
      limit: 1,
    },
  ],
});

const SINGLE_BREAKOUT_QUESTION = createOrdersCard({
  id: 12,
  name: "Single breakout",
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: COUNT,
      breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
    },
  ],
});

const MULTI_BREAKOUT_QUESTION = createOrdersCard({
  id: 13,
  name: "Multiple breakouts",
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: COUNT,
      breakouts: [
        { type: "column", name: "CREATED_AT", unit: "month" },
        {
          type: "column",
          fieldId: PRODUCTS.CREATED_AT,
          sourceFieldId: ORDERS.PRODUCT_ID,
          unit: "year",
        },
      ],
    },
  ],
});

const CARDS = [
  NO_BREAKOUT_QUESTION,
  SINGLE_BREAKOUT_QUESTION,
  MULTI_BREAKOUT_QUESTION,
];

const TEMPORAL_UNIT_PARAMETER = createMockParameter({
  id: "1",
  name: "Time grouping",
  slug: "unit_of_time",
  type: "temporal-unit",
  sectionId: "temporal-unit",
});

// The breakout that a temporal unit filter regroups, with the original unit
// that the backend replaces
const CREATED_AT_MONTH_TARGET: DashboardParameterMapping["target"] = [
  "dimension",
  [
    "field",
    ORDERS.CREATED_AT,
    { "base-type": "type/DateTime", "temporal-unit": "month" },
  ],
  { "stage-number": 0 },
];

// The category of the product of an order, through the implicit join
const CATEGORY_TARGET: DashboardParameterMapping["target"] = [
  "dimension",
  [
    "field",
    PRODUCTS.CATEGORY,
    { "base-type": "type/Text", "source-field": ORDERS.PRODUCT_ID },
  ],
  { "stage-number": 0 },
];

function isSameTarget(a: unknown, b: unknown) {
  return JSON.stringify(a) === JSON.stringify(b);
}

const UNIT_LABELS: Record<string, string> = {
  minute: "Minute",
  hour: "Hour",
  day: "Day",
  week: "Week",
  month: "Month",
  quarter: "Quarter",
  year: "Year",
};

type SentParameter = {
  id: string;
  type: string;
  value: unknown;
  target: unknown;
};

function parseBody(body: unknown): Record<string, unknown> {
  const parsed: unknown = JSON.parse(String(body ?? "{}"));
  if (!isObject(parsed) || Array.isArray(parsed)) {
    throw new Error("Expected a JSON object body");
  }
  return parsed;
}

function getSentParameters(body: unknown): SentParameter[] {
  const { parameters } = parseBody(body);
  return Array.isArray(parameters)
    ? parameters.filter(
        (parameter): parameter is SentParameter =>
          isObject(parameter) &&
          typeof parameter.id === "string" &&
          typeof parameter.type === "string",
      )
    : [];
}

function getTargetFieldId(target: unknown): unknown {
  const fieldRef: unknown = Array.isArray(target) ? target[1] : undefined;
  return Array.isArray(fieldRef) ? fieldRef[1] : undefined;
}

function hasBreakoutByCreatedAt(card: Card) {
  return card.id !== NO_BREAKOUT_QUESTION.id;
}

// Like the real API, the breakout of a card changes only when a temporal unit
// parameter with a value targets that exact breakout, and the rows are
// filtered only when a category parameter targets the joined product
// category. A parameter with any other target gets an error.
function getDashcardResult(card: Card, parameters: SentParameter[]) {
  const withValue = parameters.filter(({ value }) => value != null);
  const unitParameters = withValue.filter(
    ({ type }) => type === "temporal-unit",
  );
  const categoryParameters = withValue.filter(({ type }) =>
    type.startsWith("string/"),
  );
  const hasUnexpectedTarget =
    categoryParameters.some(
      ({ target }) => !isSameTarget(target, CATEGORY_TARGET),
    ) ||
    unitParameters.some(
      ({ target }) =>
        !hasBreakoutByCreatedAt(card) ||
        !isSameTarget(target, CREATED_AT_MONTH_TARGET),
    );
  if (hasUnexpectedTarget) {
    return "Unexpected target";
  }

  const [categoryParameter] = categoryParameters;
  const categoryText = Array.isArray(categoryParameter?.value)
    ? categoryParameter.value.join(", ")
    : "All categories";
  if (!hasBreakoutByCreatedAt(card)) {
    return categoryText;
  }

  const [unitParameter] = unitParameters;
  const unit =
    typeof unitParameter?.value === "string" ? unitParameter.value : "month";
  return `Created At: ${UNIT_LABELS[unit] ?? unit}, ${categoryText}`;
}

const DASHCARD_QUERY_URL = new RegExp(
  `/api/dashboard/${DASHBOARD_ID}/dashcard/(-?\\d+)/card/(\\d+)/query$`,
);

function setupQueryEndpoints() {
  fetchMock.post(
    DASHCARD_QUERY_URL,
    (call) => {
      const cardId = Number(call.url.match(DASHCARD_QUERY_URL)?.[2]);
      const card = checkNotNull(CARDS.find(({ id }) => id === cardId));
      return createMockDataset({
        data: {
          rows: [
            [getDashcardResult(card, getSentParameters(call.options.body))],
          ],
          cols: [
            createMockColumn({
              name: "RESULT",
              display_name: "Result",
              base_type: "type/Text",
            }),
          ],
        },
      });
    },
    { name: "dashcard-query" },
  );
  // a card added during editing runs through the card endpoint
  fetchMock.post(
    /\/api\/card\/\d+\/query$/,
    (call) => {
      const cardId = Number(call.url.match(/\/card\/(\d+)\/query$/)?.[1]);
      const card = checkNotNull(CARDS.find(({ id }) => id === cardId));
      return createMockDataset({
        data: {
          rows: [[getDashcardResult(card, [])]],
          cols: [createMockColumn({ name: "RESULT", display_name: "Result" })],
        },
      });
    },
    { name: "card-query" },
  );
}

function getLastDashcardParameters(dashcardId: number) {
  const calls = fetchMock.callHistory
    .calls("dashcard-query")
    .filter(
      ({ url }) => Number(url.match(DASHCARD_QUERY_URL)?.[1]) === dashcardId,
    );
  const lastCall = checkNotNull(calls.at(-1));
  return getSentParameters(lastCall.options.body).filter(
    ({ value }) => value != null,
  );
}

const SAMPLE_FIELDS = (DATABASE.tables ?? []).flatMap(
  (table) => table.fields ?? [],
);

// Like the real API, the saved dashboard lists the field of each mapped filter
function getParamFields(dashcards: DashboardCard[]) {
  return Object.fromEntries(
    dashcards.flatMap(({ parameter_mappings }) =>
      (parameter_mappings ?? []).flatMap(({ parameter_id, target }) => {
        const field = SAMPLE_FIELDS.find(
          ({ id }) => id === getTargetFieldId(target),
        );
        return field != null ? [[parameter_id, [field]]] : [];
      }),
    ),
  );
}

// Like the real API, a PUT stores the parameters and the dashcards it gets,
// gives new dashcards an id, and a GET returns the stored dashboard
function setupPersistedDashboardEndpoints(dashboard: Dashboard) {
  let persistedDashboard = dashboard;
  let nextDashcardId = 100;
  const toStoredDashcard = (value: unknown): DashboardCard => {
    const card = CARDS.find(
      ({ id }) => isObject(value) && id === value.card_id,
    );
    if (!isObject(value) || typeof value.id !== "number" || card == null) {
      throw new Error("Expected a saved question dashcard");
    }
    const parameterMappings: unknown = value.parameter_mappings;
    return createMockDashboardCard({
      id: value.id < 0 ? nextDashcardId++ : value.id,
      dashboard_id: dashboard.id,
      card_id: card.id,
      card,
      row: typeof value.row === "number" ? value.row : 0,
      col: typeof value.col === "number" ? value.col : 0,
      size_x: typeof value.size_x === "number" ? value.size_x : 4,
      size_y: typeof value.size_y === "number" ? value.size_y : 4,
      parameter_mappings: Array.isArray(parameterMappings)
        ? parameterMappings.filter(
            (mapping): mapping is DashboardParameterMapping =>
              isObject(mapping) && typeof mapping.parameter_id === "string",
          )
        : [],
    });
  };
  fetchMock.get(
    `path:/api/dashboard/${dashboard.id}`,
    () => persistedDashboard,
    { name: "get-dashboard" },
  );
  fetchMock.put(
    `path:/api/dashboard/${dashboard.id}`,
    (call) => {
      const body = parseBody(call.options.body);
      const savedDashcards: unknown = body.dashcards;
      const savedParameters: unknown = body.parameters;
      const dashcards = Array.isArray(savedDashcards)
        ? savedDashcards.map(toStoredDashcard)
        : persistedDashboard.dashcards;
      persistedDashboard = {
        ...persistedDashboard,
        param_fields: getParamFields(dashcards),
        parameters: Array.isArray(savedParameters)
          ? savedParameters.filter(
              (parameter): parameter is Parameter =>
                isObject(parameter) && typeof parameter.id === "string",
            )
          : persistedDashboard.parameters,
        dashcards,
      };
      return persistedDashboard;
    },
    { name: "put-dashboard" },
  );
}

function getLastSavedBody() {
  const call = checkNotNull(fetchMock.callHistory.lastCall("put-dashboard"));
  return parseBody(call.options.body);
}

function getSavedMappings(): Array<{
  cardId: unknown;
  mappings: unknown;
}> {
  const { dashcards } = getLastSavedBody();
  return (Array.isArray(dashcards) ? dashcards : []).map((dashcard) => ({
    cardId: isObject(dashcard) ? dashcard.card_id : undefined,
    mappings: isObject(dashcard) ? dashcard.parameter_mappings : undefined,
  }));
}

function getSavedParameters(): unknown[] {
  const { parameters } = getLastSavedBody();
  return Array.isArray(parameters) ? parameters : [];
}

function getCreatedParameterId(type: string) {
  const parameter = getSavedParameters().find(
    (parameter) => isObject(parameter) && parameter.type === type,
  );
  if (!isObject(parameter) || typeof parameter.id !== "string") {
    throw new Error(`Expected the saved dashboard to have a ${type} filter`);
  }
  return parameter.id;
}

function createMapping(
  parameterId: string,
  card: Card,
  target: DashboardParameterMapping["target"],
) {
  return { parameter_id: parameterId, card_id: card.id, target };
}

function createDashcard(id: number, card: Card, col: number) {
  return createMockDashboardCard({
    id,
    dashboard_id: DASHBOARD_ID,
    card_id: card.id,
    card,
    row: 0,
    col,
    size_x: 6,
    size_y: 4,
  });
}

type SetupOpts = {
  parameters?: Parameter[];
  dashcards: DashboardCard[];
  initialSearch?: string;
};

function setupEndpoints({ parameters = [], dashcards }: SetupOpts) {
  const dashboard = createMockDashboard({
    id: DASHBOARD_ID,
    name: "Test Dashboard",
    collection_id: null,
    collection: createMockCollection({ ...ROOT_COLLECTION, can_write: true }),
    parameters,
    dashcards,
  });
  const rootCollection = createMockCollection({
    ...ROOT_COLLECTION,
    can_write: true,
  });

  setupNotificationChannelsEndpoints({});
  setupSubscriptionsEndpoint([]);
  setupDatabasesEndpoints([DATABASE]);
  setupPersistedDashboardEndpoints(dashboard);
  setupDashboardQueryMetadataEndpoint(
    dashboard,
    createMockDashboardQueryMetadata({
      databases: [DATABASE],
      tables: DATABASE.tables,
    }),
  );
  setupCollectionsEndpoints({ collections: [rootCollection] });
  setupCollectionItemsEndpoint({
    collection: rootCollection,
    collectionItems: CARDS.map((card) =>
      createMockCollectionItem({
        id: card.id,
        name: card.name,
        model: "card",
        display: card.display,
        collection_id: null,
      }),
    ),
  });
  setupCollectionByIdEndpoint({ collections: [PERSONAL_COLLECTION] });
  setupCollectionItemsEndpoint({
    collection: PERSONAL_COLLECTION,
    collectionItems: [],
  });
  setupRecentViewsAndSelectionsEndpoints([]);
  setupCardsEndpoints(CARDS);
  CARDS.forEach((card) =>
    setupCardQueryMetadataEndpoint(
      card,
      createMockCardQueryMetadata({
        databases: [DATABASE],
        tables: DATABASE.tables,
      }),
    ),
  );
  setupBookmarksEndpoints([]);
  setupUserAttributesEndpoint([]);
  setupQueryEndpoints();
  fetchMock.get(
    `express:/api/dashboard/${DASHBOARD_ID}/params/:paramId/values`,
    {
      values: [["Doohickey"], ["Gadget"], ["Gizmo"], ["Widget"]],
      has_more_values: false,
    },
  );
}

function renderDashboard(initialSearch = "") {
  return renderWithProviders(
    <Route path="/dashboard/:slug" element={<DashboardApp />} />,
    {
      initialRoute: `/dashboard/${DASHBOARD_ID}${initialSearch}`,
      withRouter: true,
      withUndos: true,
      storeInitialState: {
        currentUser: CURRENT_USER,
        dashboard: createMockDashboardState(),
        entities: createMockEntitiesState({ databases: [DATABASE] }),
        settings: mockSettings({ "site-url": "http://localhost" }),
      },
    },
  );
}

async function setup(opts: SetupOpts) {
  setupEndpoints(opts);
  const { unmount } = renderDashboard(opts.initialSearch);
  await waitForDashboardToLoad();
  return { unmount };
}

function getDashcardByName(name: string) {
  return checkNotNull(
    screen
      .getAllByTestId("dashcard")
      .find((dashcard) => within(dashcard).queryByText(name) != null),
  );
}

async function expectDashcardResult(name: string, result: string) {
  await waitFor(() =>
    expect(getDashcardByName(name)).toHaveTextContent(result),
  );
}

async function startEditing() {
  await userEvent.click(screen.getByLabelText("Edit dashboard"));
}

async function addFilter(sectionName: string) {
  await userEvent.click(screen.getByLabelText("Add a filter or parameter"));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: sectionName }),
  );
  return screen.findByTestId("dashboard-parameter-sidebar");
}

async function mapDashcardTo(dashcardName: string, columnName: string) {
  await userEvent.click(
    within(getDashcardByName(dashcardName)).getByRole("button", {
      name: /Select…/,
    }),
  );
  const option = await screen.findByRole("option", { name: columnName });
  await userEvent.click(within(option).getByText(columnName));
}

async function saveDashboard() {
  await userEvent.click(
    within(screen.getByTestId("edit-bar")).getByRole("button", {
      name: "Save",
    }),
  );
  await waitFor(() =>
    expect(screen.queryByTestId("edit-bar")).not.toBeInTheDocument(),
  );
}

function getFilterWidget(name: string) {
  return within(
    screen.getByTestId("dashboard-parameters-widget-container"),
  ).getByRole("button", { name });
}

async function openFilterWidget(name: string) {
  await userEvent.click(getFilterWidget(name));
  return screen.findByTestId("parameter-value-dropdown");
}

async function pickUnit(filterName: string, unitName: string) {
  const dropdown = await openFilterWidget(filterName);
  await userEvent.click(within(dropdown).getByText(unitName));
}

async function openParameterSidebar(name: string) {
  await userEvent.click(
    within(
      screen.getByTestId("edit-dashboard-parameters-widget-container"),
    ).getByText(name),
  );
  return screen.findByTestId("dashboard-parameter-sidebar");
}

// The suggestion for an added card comes once the metadata of the card loads
async function waitForAddedCardMetadata(card: Card) {
  const routeName = `card-${card.id}-query-metadata`;
  await waitFor(() =>
    expect(fetchMock.callHistory.called(routeName)).toBe(true),
  );
  await act(() => fetchMock.callHistory.flush(true));
}

function getToasts() {
  return screen.queryAllByTestId("toast-undo");
}

function createMappedDashcard() {
  return createMockDashboardCard({
    ...createDashcard(2, SINGLE_BREAKOUT_QUESTION, 0),
    parameter_mappings: [
      createMockParameterMapping({
        parameter_id: TEMPORAL_UNIT_PARAMETER.id,
        card_id: SINGLE_BREAKOUT_QUESTION.id,
        target: CREATED_AT_MONTH_TARGET,
      }),
    ],
  });
}

async function expectMappedResult(unitName: string) {
  await expectDashcardResult(
    SINGLE_BREAKOUT_QUESTION.name,
    `Created At: ${unitName}`,
  );
}

function getSentUnits() {
  return getLastDashcardParameters(2).map(({ value }) => value);
}

describe("DashboardApp > temporal unit parameters", () => {
  beforeEach(() => {
    // The entity picker only renders the list rows that fit its measured size
    mockGetBoundingClientRect({ width: 1200, height: 800 });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("auto-wiring", () => {
    it("should auto-wire to cards with breakouts on column selection", async () => {
      await setup({
        dashcards: [
          createDashcard(1, NO_BREAKOUT_QUESTION, 0),
          createDashcard(2, SINGLE_BREAKOUT_QUESTION, 6),
          createDashcard(3, MULTI_BREAKOUT_QUESTION, 12),
        ],
      });
      await startEditing();
      await addFilter("Time grouping");

      expect(
        within(getDashcardByName(NO_BREAKOUT_QUESTION.name)).getByText(
          "No valid fields",
        ),
      ).toBeInTheDocument();
      await mapDashcardTo(SINGLE_BREAKOUT_QUESTION.name, "Created At: Month");
      const toast = await screen.findByTestId("toast-undo");
      await userEvent.click(
        within(toast).getByRole("button", { name: "Auto-connect" }),
      );
      await saveDashboard();

      const parameterId = getCreatedParameterId("temporal-unit");
      expect(getSavedMappings()).toEqual([
        { cardId: NO_BREAKOUT_QUESTION.id, mappings: [] },
        {
          cardId: SINGLE_BREAKOUT_QUESTION.id,
          mappings: [
            createMapping(
              parameterId,
              SINGLE_BREAKOUT_QUESTION,
              CREATED_AT_MONTH_TARGET,
            ),
          ],
        },
        {
          cardId: MULTI_BREAKOUT_QUESTION.id,
          mappings: [
            createMapping(
              parameterId,
              MULTI_BREAKOUT_QUESTION,
              CREATED_AT_MONTH_TARGET,
            ),
          ],
        },
      ]);

      await pickUnit("Time grouping", "Year");
      await expectDashcardResult(
        SINGLE_BREAKOUT_QUESTION.name,
        "Created At: Year",
      );
      await expectDashcardResult(
        MULTI_BREAKOUT_QUESTION.name,
        "Created At: Year",
      );
      expect(getLastDashcardParameters(3)).toEqual([
        expect.objectContaining({
          type: "temporal-unit",
          value: "year",
          target: CREATED_AT_MONTH_TARGET,
        }),
      ]);
      expect(getLastDashcardParameters(1)).toEqual([]);
      expect(getDashcardByName(NO_BREAKOUT_QUESTION.name)).toHaveTextContent(
        "All categories",
      );
    });
    it("should auto-wire only to new cards with breakouts", async () => {
      await setup({
        dashcards: [
          createDashcard(1, NO_BREAKOUT_QUESTION, 0),
          createDashcard(2, SINGLE_BREAKOUT_QUESTION, 6),
        ],
      });
      await startEditing();
      await addFilter("Time grouping");

      await mapDashcardTo(SINGLE_BREAKOUT_QUESTION.name, "Created At: Month");
      await waitFor(() =>
        expect(
          within(getDashcardByName(SINGLE_BREAKOUT_QUESTION.name)).getByRole(
            "button",
            { name: /Created At: Month/ },
          ),
        ).toBeInTheDocument(),
      );
      expect(getToasts()).toHaveLength(0);

      await userEvent.click(screen.getByLabelText("Add questions"));
      const sidebar = await screen.findByTestId("add-card-sidebar");
      await userEvent.click(
        await within(sidebar).findByRole("menuitem", {
          name: NO_BREAKOUT_QUESTION.name,
        }),
      );
      await waitFor(() =>
        expect(
          screen.getAllByText(NO_BREAKOUT_QUESTION.name, {
            selector: "[data-testid=dashcard] *",
          }),
        ).toHaveLength(2),
      );
      await waitForAddedCardMetadata(NO_BREAKOUT_QUESTION);
      expect(getToasts()).toHaveLength(0);

      await userEvent.click(
        within(sidebar).getByRole("menuitem", {
          name: MULTI_BREAKOUT_QUESTION.name,
        }),
      );
      await waitFor(() => expect(getToasts()).toHaveLength(1));
      const [toast] = getToasts();
      expect(toast).toHaveTextContent(MULTI_BREAKOUT_QUESTION.name);
      await userEvent.click(
        within(toast).getByRole("button", { name: "Auto-connect" }),
      );
      await saveDashboard();

      const parameterId = getCreatedParameterId("temporal-unit");
      expect(getSavedMappings()).toEqual(
        expect.arrayContaining([
          { cardId: NO_BREAKOUT_QUESTION.id, mappings: [] },
          {
            cardId: SINGLE_BREAKOUT_QUESTION.id,
            mappings: [
              createMapping(
                parameterId,
                SINGLE_BREAKOUT_QUESTION,
                CREATED_AT_MONTH_TARGET,
              ),
            ],
          },
          {
            cardId: MULTI_BREAKOUT_QUESTION.id,
            mappings: [
              createMapping(
                parameterId,
                MULTI_BREAKOUT_QUESTION,
                CREATED_AT_MONTH_TARGET,
              ),
            ],
          },
        ]),
      );
      expect(getSavedMappings()).toHaveLength(4);
      expect(
        getSavedMappings().filter(
          ({ cardId }) => cardId === NO_BREAKOUT_QUESTION.id,
        ),
      ).toEqual([
        { cardId: NO_BREAKOUT_QUESTION.id, mappings: [] },
        { cardId: NO_BREAKOUT_QUESTION.id, mappings: [] },
      ]);

      await pickUnit("Time grouping", "Year");
      await expectDashcardResult(
        SINGLE_BREAKOUT_QUESTION.name,
        "Created At: Year",
      );
      await expectDashcardResult(
        MULTI_BREAKOUT_QUESTION.name,
        "Created At: Year",
      );
    });

    it("should not overwrite parameter mappings for a card when doing auto-wiring", async () => {
      await setup({
        dashcards: [
          createDashcard(1, NO_BREAKOUT_QUESTION, 0),
          createDashcard(2, SINGLE_BREAKOUT_QUESTION, 6),
          createDashcard(3, MULTI_BREAKOUT_QUESTION, 12),
        ],
      });
      await startEditing();

      await addFilter("Text or Category");
      await mapDashcardTo(NO_BREAKOUT_QUESTION.name, "Category");
      await userEvent.click(
        within(await screen.findByTestId("toast-undo")).getByRole("button", {
          name: "Auto-connect",
        }),
      );

      await addFilter("Time grouping");
      await mapDashcardTo(SINGLE_BREAKOUT_QUESTION.name, "Created At: Month");
      const autoConnectButton = await waitFor(() =>
        checkNotNull(
          getToasts()
            .map((toast) =>
              within(toast).queryByRole("button", { name: "Auto-connect" }),
            )
            .find((button) => button != null),
        ),
      );
      await userEvent.click(autoConnectButton);
      await saveDashboard();

      const categoryId = getCreatedParameterId("string/=");
      const unitId = getCreatedParameterId("temporal-unit");
      expect(getSavedMappings()).toEqual([
        {
          cardId: NO_BREAKOUT_QUESTION.id,
          mappings: [
            createMapping(categoryId, NO_BREAKOUT_QUESTION, CATEGORY_TARGET),
          ],
        },
        {
          cardId: SINGLE_BREAKOUT_QUESTION.id,
          mappings: [
            createMapping(
              categoryId,
              SINGLE_BREAKOUT_QUESTION,
              CATEGORY_TARGET,
            ),
            createMapping(
              unitId,
              SINGLE_BREAKOUT_QUESTION,
              CREATED_AT_MONTH_TARGET,
            ),
          ],
        },
        {
          cardId: MULTI_BREAKOUT_QUESTION.id,
          mappings: [
            createMapping(categoryId, MULTI_BREAKOUT_QUESTION, CATEGORY_TARGET),
            createMapping(
              unitId,
              MULTI_BREAKOUT_QUESTION,
              CREATED_AT_MONTH_TARGET,
            ),
          ],
        },
      ]);

      const dropdown = await openFilterWidget("Text");
      await userEvent.click(await within(dropdown).findByText("Gadget"));
      await userEvent.click(
        within(dropdown).getByRole("button", { name: "Add filter" }),
      );
      await pickUnit("Time grouping", "Year");
      await expectDashcardResult(
        SINGLE_BREAKOUT_QUESTION.name,
        "Created At: Year, Gadget",
      );
      await expectDashcardResult(
        MULTI_BREAKOUT_QUESTION.name,
        "Created At: Year, Gadget",
      );
      await expectDashcardResult(NO_BREAKOUT_QUESTION.name, "Gadget");
      expect(getLastDashcardParameters(3)).toEqual(
        expect.arrayContaining([
          expect.objectContaining({
            id: categoryId,
            value: ["Gadget"],
            target: CATEGORY_TARGET,
          }),
          expect.objectContaining({
            id: unitId,
            value: "year",
            target: CREATED_AT_MONTH_TARGET,
          }),
        ]),
      );
      expect(getLastDashcardParameters(3)).toHaveLength(2);

      await userEvent.click(
        within(getFilterWidget("Text")).getByRole("button", {
          name: "Clear",
        }),
      );
      await expectDashcardResult(
        SINGLE_BREAKOUT_QUESTION.name,
        "Created At: Year, All categories",
      );
      await expectDashcardResult(
        MULTI_BREAKOUT_QUESTION.name,
        "Created At: Year, All categories",
      );
      expect(getLastDashcardParameters(3)).toEqual([
        expect.objectContaining({
          id: unitId,
          value: "year",
          target: CREATED_AT_MONTH_TARGET,
        }),
      ]);
    });
  });
  describe("parameter settings", () => {
    it("should set available temporal units and clear a default value outside of them", async () => {
      await setup({
        parameters: [TEMPORAL_UNIT_PARAMETER],
        dashcards: [createMappedDashcard()],
      });
      await startEditing();
      const sidebar = await openParameterSidebar(TEMPORAL_UNIT_PARAMETER.name);

      await userEvent.click(
        within(sidebar).getByRole("button", { name: "No default" }),
      );
      await userEvent.click(
        within(await screen.findByTestId("parameter-value-dropdown")).getByText(
          "Year",
        ),
      );
      await waitFor(() =>
        expect(
          within(sidebar).getByLabelText("Default value"),
        ).toHaveTextContent("Year"),
      );

      await userEvent.click(
        within(sidebar).getByRole("button", { name: "All" }),
      );
      const units = await screen.findByRole("listbox", {
        name: "Time grouping options",
      });
      await userEvent.click(
        within(units).getByRole("option", { name: "Month" }),
      );
      expect(
        within(units).getByRole("option", { name: "Month" }),
      ).not.toBeChecked();
      expect(within(sidebar).getByLabelText("Default value")).toHaveTextContent(
        "Year",
      );

      await userEvent.click(
        within(units).getByRole("option", { name: "Year" }),
      );
      expect(
        await within(sidebar).findByRole("button", { name: "No default" }),
      ).toBeInTheDocument();

      // the first click selects all units, the second one clears them
      await userEvent.click(
        within(units).getByRole("option", { name: "Select all" }),
      );
      await userEvent.click(
        within(units).getByRole("option", { name: "Select all" }),
      );
      await userEvent.click(
        within(units).getByRole("option", { name: "Month" }),
      );
      await userEvent.click(
        within(units).getByRole("option", { name: "Year" }),
      );
      await userEvent.click(
        within(sidebar).getByRole("button", { name: "Done" }),
      );
      await saveDashboard();

      const [savedParameter] = getSavedParameters();
      expect(savedParameter).toMatchObject({
        id: TEMPORAL_UNIT_PARAMETER.id,
        temporal_units: ["month", "year"],
      });
      expect(savedParameter).not.toHaveProperty("default");

      const dropdown = await openFilterWidget(TEMPORAL_UNIT_PARAMETER.name);
      expect(within(dropdown).getByText("Month")).toBeInTheDocument();
      expect(within(dropdown).queryByText("Day")).not.toBeInTheDocument();
      await userEvent.click(within(dropdown).getByText("Year"));
      await expectMappedResult("Year");
      expect(getSentUnits()).toEqual(["year"]);
    });

    it("should be able to set the default value and make it required", async () => {
      const { unmount } = await setup({
        parameters: [TEMPORAL_UNIT_PARAMETER],
        dashcards: [createMappedDashcard()],
      });

      await startEditing();
      let sidebar = await openParameterSidebar(TEMPORAL_UNIT_PARAMETER.name);
      await userEvent.click(
        within(sidebar).getByRole("button", { name: "No default" }),
      );
      await userEvent.click(
        within(await screen.findByTestId("parameter-value-dropdown")).getByText(
          "Year",
        ),
      );
      await saveDashboard();
      expect(getSavedParameters()).toEqual([
        expect.objectContaining({
          id: TEMPORAL_UNIT_PARAMETER.id,
          default: "year",
        }),
      ]);
      expect(getFilterWidget(TEMPORAL_UNIT_PARAMETER.name)).toHaveTextContent(
        "Year",
      );
      await expectMappedResult("Year");
      expect(getSentUnits()).toEqual(["year"]);

      await userEvent.click(
        within(getFilterWidget(TEMPORAL_UNIT_PARAMETER.name)).getByRole(
          "button",
          { name: "Clear" },
        ),
      );
      await expectMappedResult("Month");
      expect(getSentUnits()).toEqual([]);

      unmount();
      fetchMock.clearHistory();
      renderDashboard();
      await waitForDashboardToLoad();
      await waitFor(() =>
        expect(getFilterWidget(TEMPORAL_UNIT_PARAMETER.name)).toHaveTextContent(
          "Year",
        ),
      );
      await expectMappedResult("Year");
      expect(getSentUnits()).toEqual(["year"]);

      await startEditing();
      sidebar = await openParameterSidebar(TEMPORAL_UNIT_PARAMETER.name);
      await userEvent.click(
        within(sidebar).getByLabelText("Always require a value"),
      );
      await saveDashboard();
      expect(getSavedParameters()).toEqual([
        expect.objectContaining({
          id: TEMPORAL_UNIT_PARAMETER.id,
          default: "year",
          required: true,
        }),
      ]);

      const dropdown = await openFilterWidget(TEMPORAL_UNIT_PARAMETER.name);
      expect(within(dropdown).getByText("Day")).toBeInTheDocument();
      await userEvent.click(within(dropdown).getByText("Quarter"));
      await expectMappedResult("Quarter");
      expect(getSentUnits()).toEqual(["quarter"]);

      await userEvent.click(
        within(getFilterWidget(TEMPORAL_UNIT_PARAMETER.name)).getByRole(
          "button",
          { name: "Reset filter to default state" },
        ),
      );
      await expectMappedResult("Year");
      expect(getSentUnits()).toEqual(["year"]);
    });
  });

  describe("query string parameters", () => {
    const parameter = createMockParameter({
      ...TEMPORAL_UNIT_PARAMETER,
      temporal_units: ["month", "quarter"],
    });

    it("should ignore an invalid temporal unit value from the url", async () => {
      await setup({
        parameters: [parameter],
        dashcards: [createMappedDashcard()],
        initialSearch: "?unit_of_time=invalid",
      });

      await expectMappedResult("Month");
      expect(getSentUnits()).toEqual([]);
      expect(getFilterWidget(parameter.name)).toHaveTextContent(parameter.name);
      expect(getFilterWidget(parameter.name)).not.toHaveTextContent(/invalid/i);
    });

    it("should accept a valid temporal unit value from the url outside of the allowlist", async () => {
      await setup({
        parameters: [parameter],
        dashcards: [createMappedDashcard()],
        initialSearch: "?unit_of_time=year",
      });

      await expectMappedResult("Year");
      expect(getSentUnits()).toEqual(["year"]);
      expect(getFilterWidget(parameter.name)).toHaveTextContent("Year");
    });
  });
});
