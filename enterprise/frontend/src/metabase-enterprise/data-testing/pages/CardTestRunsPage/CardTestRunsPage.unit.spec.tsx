import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupGetDataTestEndpointWithResponse,
  setupListDataTestRunsEndpoint,
  setupRunDataTestEndpoint,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type { CardTest } from "metabase-types/api";
import {
  createMockCard,
  createMockCardTest,
  createMockCollection,
  createMockDataTestRun,
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockDatabase,
  createMockListDataTestRunsResponse,
} from "metabase-types/api/mocks";

import { CardTestRunsPage } from "./CardTestRunsPage";

const RUN_ID = 5;
const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  initialRoute?: string;
  canRun?: boolean;
  test?: CardTest;
};

function setup({
  initialRoute = Urls.dataStudioMetricTestRuns(1, 2),
  canRun = true,
  test = createMockCardTest({
    id: 2,
    card_id: 1,
    name: "Refunds",
    can_run: canRun,
  }),
}: SetupOpts = {}) {
  let currentTest = test;
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupCardEndpoints(
    createMockCard({ id: 1, type: "metric", name: "Revenue", database_id: 1 }),
  );
  setupDatabasesEndpoints([createMockDatabase({ id: 1 })]);
  setupGetDataTestEndpointWithResponse("card", test.id, () => currentTest);
  setupGetDataTestEndpointError("card", MISSING_TEST_ID, {
    status: 404,
    body: "No such test",
  });
  setupGetDataTestEndpoint(
    "card",
    createMockCardTest({ id: SLOW_TEST_ID, card_id: 1 }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunDataTestEndpoint("card", 2, {
    status: "passed",
    expectations: [],
    tables: {},
  });
  setupListDataTestRunsEndpoint(
    createMockListDataTestRunsResponse({
      data: [
        createMockDataTestRunWithUser({
          id: RUN_ID,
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

  const { router } = renderWithProviders(
    <Route
      path="/data-studio/library/metrics/:cardId/tests/:testId/runs"
      element={<CardTestRunsPage />}
    />,
    {
      withRouter: true,
      initialRoute,
    },
  );

  return {
    router,
    setTest: (test: CardTest) => {
      currentTest = test;
    },
  };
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

  it("disables running for users who can't run the test", async () => {
    setup({ canRun: false });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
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

  it("opens the page of a run", async () => {
    const { router } = setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/library/metrics/1/tests/2/runs/5",
      ),
    );
  });

  it("links a run to the URL of its page", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute("href", "/data-studio/library/metrics/1/tests/2/runs/5");
  });

  it("enables running when a run that was in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });

    try {
      const test = createMockCardTest({ id: 2, card_id: 1 });
      const { setTest } = setup({
        test: {
          ...test,
          last_run: createMockDataTestRun({
            test_type: "card",
            status: "started",
          }),
        },
      });
      expect(
        await screen.findByRole("button", { name: /Running now/ }),
      ).toBeDisabled();

      setTest({
        ...test,
        last_run: createMockDataTestRun({
          test_type: "card",
          status: "passed",
        }),
      });
      act(() => {
        jest.advanceTimersByTime(POLLING_INTERVAL);
      });

      await waitFor(() =>
        expect(screen.getByTestId("run-button")).toBeEnabled(),
      );
    } finally {
      jest.useRealTimers();
    }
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
