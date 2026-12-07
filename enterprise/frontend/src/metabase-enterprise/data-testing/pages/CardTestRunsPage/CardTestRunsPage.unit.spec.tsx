import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetCardTestEndpoint,
  setupGetCardTestEndpointError,
  setupListDataTestRunsEndpoint,
  setupRunCardTestEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockCard,
  createMockCardTest,
  createMockCollection,
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockDatabase,
  createMockListDataTestRunsResponse,
} from "metabase-types/api/mocks";

import { CardTestRunsPage } from "./CardTestRunsPage";

const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  initialRoute?: string;
};

function setup({
  initialRoute = Urls.dataStudioMetricTestRuns(1, 2),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({ id: 1, native_permissions: "write" }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupCardEndpoints(
    createMockCard({ id: 1, type: "metric", name: "Revenue", database_id: 1 }),
  );
  setupGetCardTestEndpoint(
    createMockCardTest({ id: 2, card_id: 1, name: "Refunds" }),
  );
  setupGetCardTestEndpointError(MISSING_TEST_ID, {
    status: 404,
    message: "No such test",
  });
  setupGetCardTestEndpoint(
    createMockCardTest({ id: SLOW_TEST_ID, card_id: 1 }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunCardTestEndpoint(2, {
    status: "passed",
    expectations: [],
    tables: {},
  });
  setupListDataTestRunsEndpoint(
    createMockListDataTestRunsResponse({
      data: [
        createMockDataTestRunWithUser({
          id: 1,
          test_type: "card",
          test_id: 2,
          status: "failed",
          initiated_by_user: createMockDataTestRunUser({
            common_name: "Ada Admin",
          }),
        }),
      ],
      total: 1,
    }),
  );

  renderWithProviders(
    <Route
      path="/data-studio/library/metrics/:cardId/tests/:testId/runs"
      element={<CardTestRunsPage />}
    />,
    {
      withRouter: true,
      initialRoute,
    },
  );
}

describe("CardTestRunsPage", () => {
  it("lists the runs of the card test", async () => {
    setup();

    const row = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(row).getByText("Failed")).toBeInTheDocument();

    expect(
      fetchMock.callHistory.called("path:/api/ee/data-test-run", {
        method: "GET",
        query: { "test-type": "card", "test-id": "2" },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ initialRoute: Urls.dataStudioMetricTestRuns(1, SLOW_TEST_ID) });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("card-test-runs")).not.toBeInTheDocument();
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioMetricTestRuns(1, MISSING_TEST_ID) });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it("loads the runs again after a run", async () => {
    setup();
    await screen.findByRole("row", { name: /Ada Admin/ });

    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/data-test-run", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("links the selected run back to the metric", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    const sidebar = await screen.findByTestId("data-test-run-sidebar");
    expect(
      await within(sidebar).findByRole("link", { name: "Revenue" }),
    ).toHaveAttribute("href", Urls.dataStudioMetric(1));
  });

  it("selects the Runs tab on a runs URL that ends in a slash", async () => {
    setup({ initialRoute: `${Urls.dataStudioMetricTestRuns(1, 2)}/` });

    expect(await screen.findByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(screen.getByRole("tab", { name: "Overview" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });
});
