import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupCreateDataTestEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupListTestFixturesEndpoint,
  setupUpdateDataTestEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockCard,
  createMockCardTest,
  createMockCollection,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { CardTestEditPage } from "./CardTestEditPage";

const CARD_ID = 42;
const DATABASE_ID = 1;
const TEST_ID = 5;
const CREATED_TEST_ID = 6;

const EXISTING_TEST = createMockCardTest({
  id: TEST_ID,
  card_id: CARD_ID,
  name: "Revenue ignores refunds",
  description: "Only paid orders count",
  now: "2026-01-15T10:30:00Z",
  inputs: [
    {
      table: { schema: "public", name: "orders" },
      ...createMockDataTestRowsData({
        columns: [{ name: "total", cast_type: "numeric" }],
        rows: [{ total: 10 }],
      }),
    },
  ],
  expectations: [
    createMockDataTestEqualsExpectation({
      name: "Output",
      columns: [{ name: "revenue", cast_type: "numeric" }],
      rows: [{ revenue: 10 }],
    }),
  ],
});

const NEW_TEST_URL = Urls.newDataTest(Urls.dataStudioMetricTestList(CARD_ID));
const EDIT_TEST_URL = Urls.dataTestEdit(
  Urls.dataStudioMetricTest(CARD_ID, TEST_ID),
);

type SetupOpts = {
  initialRoute: string;
  canWriteCard?: boolean;
};

function setup({ initialRoute, canWriteCard = true }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupCardEndpoints(
    createMockCard({
      id: CARD_ID,
      type: "metric",
      name: "Revenue",
      database_id: DATABASE_ID,
      can_write: canWriteCard,
    }),
  );
  setupDatabasesEndpoints([
    createMockDatabase({ id: DATABASE_ID, native_permissions: "write" }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupGetDataTestEndpoint("card", EXISTING_TEST);
  setupUpdateDataTestEndpoint("card", EXISTING_TEST);
  setupCreateDataTestEndpoint(
    "card",
    createMockCardTest({ id: CREATED_TEST_ID, card_id: CARD_ID }),
  );
  setupListTestFixturesEndpoint([]);

  return renderWithProviders(
    <>
      <Route
        path="/data-studio/library/metrics/:cardId/tests/new"
        element={<CardTestEditPage />}
      />
      <Route
        path="/data-studio/library/metrics/:cardId/tests/:testId/edit"
        element={<CardTestEditPage />}
      />
      <Route
        path="/data-studio/library/metrics/:cardId/tests/:testId"
        element={<div>Test page</div>}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: createMockState({
        settings: mockSettings({ "system-timezone": "UTC" }),
      }),
    },
  );
}

describe("CardTestEditPage", () => {
  it("creates a metric test for the metric and opens it", async () => {
    const { router } = setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "Paid only",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(
      Urls.dataStudioMetricTest(CARD_ID, CREATED_TEST_ID),
    );
    expect(
      fetchMock.callHistory.called("path:/api/ee/card-test", {
        method: "POST",
        body: {
          card_id: CARD_ID,
          name: "Paid only",
          description: null,
          now: null,
          inputs: [
            {
              table: { name: "orders" },
              format: "rows",
              columns: [{ name: "id", cast_type: "integer" }],
              rows: [],
            },
          ],
          expectations: [
            {
              type: "equals",
              name: "Check 1",
              format: "rows",
              columns: [{ name: "id", cast_type: "integer" }],
              rows: [],
            },
          ],
        },
      }),
    ).toBe(true);
  });

  it("edits a metric test and keeps its fixed current time", async () => {
    setup({ initialRoute: EDIT_TEST_URL });

    const nameInput = await screen.findByTestId("data-test-name-input");
    expect(nameInput).toHaveValue("Revenue ignores refunds");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Revenue drops refunds");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called(`path:/api/ee/card-test/${TEST_ID}`, {
        method: "PUT",
        body: {
          name: "Revenue drops refunds",
          description: "Only paid orders count",
          now: "2026-01-15T10:30:00Z",
          inputs: EXISTING_TEST.inputs,
          expectations: EXISTING_TEST.expectations,
        },
      }),
    ).toBe(true);
  });

  it("refuses to edit tests of a metric the user can't edit", async () => {
    setup({ initialRoute: NEW_TEST_URL, canWriteCard: false });

    expect(
      await screen.findByText("You can't edit tests here."),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("data-test-name-input"),
    ).not.toBeInTheDocument();
  });
});
