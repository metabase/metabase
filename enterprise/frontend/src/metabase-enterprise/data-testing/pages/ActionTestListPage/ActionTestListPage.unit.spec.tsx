import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpointError,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupListDataTestsEndpoint,
  setupListDataTestsEndpointError,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { ActionTest, WritebackAction } from "metabase-types/api";
import {
  createMockActionTest,
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestRun,
  createMockDatabase,
  createMockImplicitQueryAction,
  createMockQueryAction,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { ActionTestOverviewPage } from "../ActionTestOverviewPage";

import { ActionTestListPage } from "./ActionTestListPage";

const ACTION_ID = 42;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  tests?: ActionTest[];
  listRequest?: "succeeds" | "fails" | "slow";
  canRunNativeQueries?: boolean;
  hasActionsEnabled?: boolean;
  hasDatabaseListError?: boolean;
  action?: WritebackAction;
};

function setup({
  tests = [],
  listRequest = "succeeds",
  canRunNativeQueries = true,
  hasActionsEnabled = true,
  hasDatabaseListError = false,
  action = createMockQueryAction({
    id: ACTION_ID,
    name: "Refund order",
    database_id: 1,
  }),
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
        native_permissions: canRunNativeQueries ? "write" : "none",
        settings: { "database-enable-actions": hasActionsEnabled },
      }),
    ]);
  }
  setupActionEndpoints(action);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  if (listRequest === "fails") {
    setupListDataTestsEndpointError("action", "The tests could not be loaded");
  } else if (listRequest === "slow") {
    setupListDataTestsEndpoint("action", tests, { delay: SLOW_RESPONSE_DELAY });
  } else {
    setupListDataTestsEndpoint("action", tests);
  }
  tests.forEach((test) => setupGetDataTestEndpoint("action", test));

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
        path="/data-studio/actions/:actionId/tests"
        element={<ActionTestListPage />}
      />
      <Route
        path="/data-studio/actions/:actionId/tests/:testId"
        element={<ActionTestOverviewPage />}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute: Urls.dataStudioActionTestList(ACTION_ID),
      storeInitialState,
    },
  );
  return { router };
}

describe("ActionTestListPage", () => {
  it("lists the tests of the action with their checks and last run", async () => {
    setup({
      tests: [
        createMockActionTest({
          id: 1,
          action_id: ACTION_ID,
          name: "Refund marks only that order",
          expectations: [
            createMockDataTestEmptyExpectation({ name: "order 1 is refunded" }),
            createMockDataTestEmptyExpectation({ name: "order 2 is paid" }),
          ],
          last_run: createMockDataTestRun({
            test_type: "action",
            status: "passed",
          }),
        }),
        createMockActionTest({
          id: 2,
          action_id: ACTION_ID,
          name: "Refund keeps the total",
          last_run: createMockDataTestRun({
            id: 2,
            test_type: "action",
            status: "failed",
          }),
        }),
        createMockActionTest({
          id: 3,
          action_id: ACTION_ID,
          name: "Refund of a missing order",
        }),
      ],
    });

    const passedRow = await findRow("Refund marks only that order");
    expect(within(passedRow).getByText("2")).toBeInTheDocument();
    expect(within(passedRow).getByText(/Last run/)).toBeInTheDocument();

    const failedRow = await findRow("Refund keeps the total");
    expect(within(failedRow).getByText(/Failed/)).toBeInTheDocument();

    const neverRunRow = await findRow("Refund of a missing order");
    expect(
      within(neverRunRow).queryByText(/Last run|Failed/),
    ).not.toBeInTheDocument();
  });

  it("asks only for the tests of this action", async () => {
    setup();

    expect(await screen.findByText("No tests yet")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/action-test", {
        method: "GET",
        query: { "action-id": String(ACTION_ID), "include-archived": "true" },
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

  it("shows the Tests tab of the action as selected", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("runs a test from the row menu and reloads the list", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
    });
    setupRunDataTestEndpoint("action", 1, {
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
        fetchMock.callHistory.called("path:/api/ee/action-test/1/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/action-test", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("shows why the API refused a run from the row menu", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
    });
    setupRunDataTestEndpointError("action", 1, {
      status: 422,
      body: {
        message: "The action's database has actions turned off.",
        "error-code": "action-test.actions-disabled",
      },
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    );

    expect(
      await screen.findByText("The action's database has actions turned off."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Failed to run the test"),
    ).not.toBeInTheDocument();
  });

  it("shows the error when the databases can't be loaded", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
      hasDatabaseListError: true,
    });

    expect(
      await screen.findByText("Databases are unavailable"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Refunds")).not.toBeInTheDocument();
  });

  it("reloads the list after a run from the row menu that ends in an error", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
    });
    setupRunDataTestEndpointError("action", 1, {
      status: 422,
      body: {
        message: "The action's query failed.",
        "error-code": "action-test.query-failed",
      },
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    );

    expect(
      await screen.findByText("The action's query failed."),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/action-test", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("says that only query actions can be tested when the action is of another type", async () => {
    setup({
      action: createMockImplicitQueryAction({
        id: ACTION_ID,
        name: "Update order",
        database_id: 1,
      }),
    });

    expect(
      await screen.findByText("Only query actions can be tested"),
    ).toBeInTheDocument();
    expect(screen.queryByText("No tests yet")).not.toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/action-test", {
        method: "GET",
      }),
    ).toBe(false);
  });

  it("opens a test when its row is clicked", async () => {
    const { router } = setup({
      tests: [
        createMockActionTest({ id: 5, action_id: ACTION_ID, name: "Refunds" }),
      ],
    });

    await userEvent.click(await screen.findByText("Refunds"));

    expect(
      await screen.findByTestId("action-test-overview"),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/data-studio/actions/42/tests/5");
  });

  it("links to the runs of a test from the row menu", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 5, action_id: ACTION_ID, name: "Refunds" }),
      ],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));

    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toHaveAttribute("href", "/data-studio/actions/42/tests/5/runs");
  });

  it("links to the runs of a test, without offering to run it, for users who can't run native queries on the database", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
      canRunNativeQueries: false,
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

  it("links to the runs of a test, without offering to run it, when actions are disabled for the database", async () => {
    setup({
      tests: [
        createMockActionTest({ id: 1, action_id: ACTION_ID, name: "Refunds" }),
      ],
      hasActionsEnabled: false,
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
});

function findRow(name: string) {
  return screen.findByRole("row", { name: new RegExp(name) });
}
