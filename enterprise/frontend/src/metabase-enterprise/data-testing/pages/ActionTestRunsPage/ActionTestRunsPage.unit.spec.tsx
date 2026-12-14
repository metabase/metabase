import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpointError,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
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
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type { ActionTest } from "metabase-types/api";
import {
  createMockActionTest,
  createMockCollection,
  createMockDataTestRun,
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockDatabase,
  createMockListDataTestRunsResponse,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { ActionTestRunsPage } from "./ActionTestRunsPage";

const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  test?: ActionTest;
  hasDatabaseListError?: boolean;
  initialRoute?: string;
};

function setup({
  test = createMockActionTest({ id: 2, action_id: 1, name: "Refunds" }),
  hasDatabaseListError = false,
  initialRoute = Urls.dataStudioActionTestRuns(1, 2),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  if (hasDatabaseListError) {
    setupDatabaseListEndpointError({
      status: 500,
      body: { message: "Databases are unavailable" },
    });
  } else {
    setupDatabasesEndpoints([
      createMockDatabase({
        id: 1,
        native_permissions: "write",
        settings: { "database-enable-actions": true },
      }),
    ]);
  }
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  setupActionEndpoints(
    createMockQueryAction({ id: 1, name: "Refund order", database_id: 1 }),
  );
  let currentTest = test;
  setupGetDataTestEndpointWithResponse("action", test.id, () => currentTest);
  setupGetDataTestEndpoint(
    "action",
    createMockActionTest({ id: SLOW_TEST_ID, action_id: 1 }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunDataTestEndpoint("action", 2, {
    status: "passed",
    expectations: [],
    tables: {},
  });
  setupListDataTestRunsEndpoint(
    createMockListDataTestRunsResponse({
      data: [
        createMockDataTestRunWithUser({
          id: 1,
          test_type: "action",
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
      path="/data-studio/actions/:actionId/tests/:testId/runs"
      element={<ActionTestRunsPage />}
    />,
    {
      withRouter: true,
      initialRoute,
    },
  );

  return {
    router,
    setTest: (test: ActionTest) => {
      currentTest = test;
    },
  };
}

describe("ActionTestRunsPage", () => {
  it("lists the runs of the action test", async () => {
    setup();

    const row = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(row).getByText("Failed")).toBeInTheDocument();

    expect(
      fetchMock.callHistory.called("path:/api/ee/data-test-run", {
        method: "GET",
        query: { "test-type": "action", "test-id": "2" },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ initialRoute: Urls.dataStudioActionTestRuns(1, SLOW_TEST_ID) });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("action-test-runs")).not.toBeInTheDocument();
  });

  it("selects the Runs tab", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(screen.getByRole("tab", { name: "Overview" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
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

  it("shows the error when the databases can't be loaded", async () => {
    setup({ hasDatabaseListError: true });

    expect(
      await screen.findByText("Databases are unavailable"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
  });

  it("opens the page of a run", async () => {
    const { router } = setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/actions/1/tests/2/runs/1",
      ),
    );
  });

  it("enables running when a run that was in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });

    try {
      const test = createMockActionTest({ id: 2, action_id: 1 });
      const { setTest } = setup({
        test: {
          ...test,
          last_run: createMockDataTestRun({
            test_type: "action",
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
          test_type: "action",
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
});
