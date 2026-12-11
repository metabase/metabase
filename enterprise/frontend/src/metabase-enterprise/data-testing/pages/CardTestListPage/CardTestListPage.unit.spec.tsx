import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupDeleteDataTestEndpoint,
  setupGetDataTestEndpoint,
  setupListDataTestsEndpoint,
  setupListDataTestsEndpointError,
  setupMetricEndpoint,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
} from "__support__/server-mocks";
import { setupBookmarksEndpoints } from "__support__/server-mocks/bookmark";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { CardTest } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCardTest,
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRun,
  createMockDataset,
  createMockMetric,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { CardTestOverviewPage } from "../CardTestOverviewPage";

import { CardTestListPage } from "./CardTestListPage";

const CARD_ID = 42;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  tests?: CardTest[];
  isArchived?: boolean;
  canWriteCard?: boolean;
  listRequest?: "succeeds" | "fails" | "slow";
};

function setup({
  tests = [],
  isArchived = false,
  canWriteCard = true,
  listRequest = "succeeds",
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createSampleDatabase();
  const card = createMockCard({
    id: CARD_ID,
    type: "metric",
    name: "Revenue",
    archived: isArchived,
    can_write: canWriteCard,
    database_id: SAMPLE_DB_ID,
    table_id: ORDERS_ID,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    }),
  });
  setupCardEndpoints(card);
  setupDatabasesEndpoints([database]);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({ databases: [database] }),
  );
  setupCardQueryEndpoints(card, createMockDataset());
  setupMetricEndpoint(createMockMetric({ id: card.id, name: card.name }));
  setupCollectionsEndpoints({ collections: [createMockCollection()] });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupBookmarksEndpoints([]);
  setupListNotificationEndpoints({ card_id: card.id }, []);
  if (listRequest === "fails") {
    setupListDataTestsEndpointError("card", "The tests could not be loaded");
  } else if (listRequest === "slow") {
    setupListDataTestsEndpoint("card", tests, { delay: SLOW_RESPONSE_DELAY });
  } else {
    setupListDataTestsEndpoint("card", tests);
  }
  tests.forEach((test) => setupGetDataTestEndpoint("card", test));

  const storeInitialState = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transforms-testing": true,
      }),
    }),
  });
  setupEnterpriseOnlyPlugin("data-testing");

  const { router } = renderWithProviders(
    <>
      <Route
        path="/data-studio/library/metrics/:cardId/tests"
        element={<CardTestListPage />}
      />
      <Route
        path="/data-studio/library/metrics/:cardId/tests/:testId"
        element={<CardTestOverviewPage />}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute: Urls.dataStudioMetricTestList(CARD_ID),
      storeInitialState,
    },
  );
  return { router };
}

describe("CardTestListPage", () => {
  it("lists the tests of the metric with their checks and last run", async () => {
    setup({
      tests: [
        createMockCardTest({
          id: 1,
          card_id: CARD_ID,
          name: "Revenue ignores refunds",
          expectations: [
            createMockDataTestEqualsExpectation(),
            createMockDataTestEmptyExpectation(),
          ],
          last_run: createMockDataTestRun({
            test_type: "card",
            status: "passed",
          }),
        }),
        createMockCardTest({
          id: 2,
          card_id: CARD_ID,
          name: "Pending orders are excluded",
          last_run: createMockDataTestRun({
            id: 2,
            test_type: "card",
            status: "failed",
          }),
        }),
        createMockCardTest({
          id: 3,
          card_id: CARD_ID,
          name: "Null totals count as zero",
        }),
      ],
    });

    const passedRow = await findRow("Revenue ignores refunds");
    expect(within(passedRow).getByText("2")).toBeInTheDocument();
    expect(within(passedRow).getByText(/Last run/)).toBeInTheDocument();

    const failedRow = await findRow("Pending orders are excluded");
    expect(within(failedRow).getByText(/Failed/)).toBeInTheDocument();

    const neverRunRow = await findRow("Null totals count as zero");
    expect(
      within(neverRunRow).queryByText(/Last run|Failed/),
    ).not.toBeInTheDocument();
  });

  it("asks for the tests of this metric, also when it is archived", async () => {
    setup({ isArchived: true });

    expect(await screen.findByText("No tests yet")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/card-test", {
        method: "GET",
        query: { "card-id": String(CARD_ID), "include-archived": "true" },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the tests load", async () => {
    setup({ listRequest: "slow" });

    expect(
      await screen.findByRole("tab", { name: "Tests" }),
    ).toBeInTheDocument();
    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByText("No tests yet")).not.toBeInTheDocument();
  });

  it("shows the error when the tests can't be loaded", async () => {
    setup({ listRequest: "fails" });

    expect(
      await screen.findByText("The tests could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows the Tests tab of the metric as selected", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("runs a test from the row menu and reloads the list", async () => {
    setup({
      tests: [createMockCardTest({ id: 1, card_id: CARD_ID, name: "Refunds" })],
    });
    setupRunDataTestEndpoint("card", 1, {
      status: "passed",
      expectations: [],
      tables: {},
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/ee/card-test/1/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("shows the reason why a run from the row menu was refused", async () => {
    setup({
      tests: [createMockCardTest({ id: 1, card_id: CARD_ID, name: "Refunds" })],
    });
    setupRunDataTestEndpointError("card", 1, {
      status: 400,
      body: {
        message: "Add an input for public.customers.",
        "error-code": "card-test.missing-inputs",
      },
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    );

    expect(await screen.findByTestId("toast-undo")).toHaveTextContent(
      "Add an input for public.customers.",
    );
  });

  it("opens a test when its row is clicked", async () => {
    const { router } = setup({
      tests: [createMockCardTest({ id: 5, card_id: CARD_ID, name: "Refunds" })],
    });

    await userEvent.click(await screen.findByText("Refunds"));

    expect(await screen.findByTestId("card-test-overview")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(
      Urls.dataStudioMetricTest(CARD_ID, 5),
    );
  });

  it("links to the runs of a test from the row menu", async () => {
    setup({
      tests: [createMockCardTest({ id: 5, card_id: CARD_ID, name: "Refunds" })],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));

    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTestRuns(CARD_ID, 5));
  });

  it("links to editing a test and deletes it from the row menu", async () => {
    setup({
      tests: [createMockCardTest({ id: 5, card_id: CARD_ID, name: "Refunds" })],
    });
    setupDeleteDataTestEndpoint("card", 5);

    expect(
      await screen.findByRole("link", { name: /New test/ }),
    ).toHaveAttribute(
      "href",
      Urls.newDataTest(Urls.dataStudioMetricTestList(CARD_ID)),
    );
    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /Edit test/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestEdit(Urls.dataStudioMetricTest(CARD_ID, 5)),
    );

    await userEvent.click(
      screen.getByRole("menuitem", { name: /Delete test/ }),
    );
    const modal = await screen.findByRole("dialog", {
      name: "Delete Refunds?",
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete" }),
    );

    expect(await screen.findByText("Test deleted")).toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test", {
          method: "GET",
        }),
      ).toHaveLength(2),
    );
    expect(
      fetchMock.callHistory.called("path:/api/ee/card-test/5", {
        method: "DELETE",
      }),
    ).toBe(true);
  });

  it("offers neither editing nor deleting a test of a metric the user can't edit", async () => {
    setup({
      canWriteCard: false,
      tests: [createMockCardTest({ id: 5, card_id: CARD_ID, name: "Refunds" })],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Edit test/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Delete test/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /New test/ }),
    ).not.toBeInTheDocument();
  });

  it('offers "View runs" and not "Run test" when the user can run none of the tests', async () => {
    setup({
      tests: [
        createMockCardTest({
          id: 1,
          card_id: CARD_ID,
          name: "Refunds",
          can_run: false,
        }),
      ],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Run test/ }),
    ).not.toBeInTheDocument();
  });

  it("offers to run a test only in the rows of tests the user can run", async () => {
    setup({
      tests: [
        createMockCardTest({
          id: 1,
          card_id: CARD_ID,
          name: "Refunds",
          can_run: true,
        }),
        createMockCardTest({
          id: 2,
          card_id: CARD_ID,
          name: "Discounts",
          can_run: false,
        }),
      ],
    });

    const runnableRow = await findRow("Refunds");
    const refusedRow = await findRow("Discounts");
    await userEvent.click(within(runnableRow).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    ).toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
    await waitFor(() =>
      expect(screen.queryAllByRole("menuitem")).toHaveLength(0),
    );

    await userEvent.click(within(refusedRow).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Run test/ }),
    ).not.toBeInTheDocument();
  });
});

function findRow(name: string) {
  return screen.findByRole("row", { name: new RegExp(name) });
}
