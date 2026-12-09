import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpointError,
  setupDatabasesEndpoints,
  setupGetActionEndpointError,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { actionApi } from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type {
  ActionTest,
  WritebackAction,
  WritebackParameter,
} from "metabase-types/api";
import {
  createMockActionParameter,
  createMockActionTest,
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
  createMockDatabase,
  createMockImplicitQueryAction,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { ActionTestOverviewPage } from "./ActionTestOverviewPage";

const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  test?: ActionTest;
  canRunNativeQueries?: boolean;
  hasActionsEnabled?: boolean;
  hasDatabaseListError?: boolean;
  actionParameters?: WritebackParameter[];
  action?: WritebackAction;
  runError?: { status: number; body: Record<string, unknown> };
  initialRoute?: string;
};

function setup({
  test = createMockActionTest({
    id: 2,
    action_id: 1,
    name: "Refund marks only that order",
  }),
  canRunNativeQueries = true,
  hasActionsEnabled = true,
  hasDatabaseListError = false,
  actionParameters = [],
  action = createMockQueryAction({
    id: 1,
    name: "Refund order",
    database_id: 1,
    parameters: actionParameters,
  }),
  runError,
  initialRoute = Urls.dataStudioActionTest(1, test.id),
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
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  setupActionEndpoints(action);
  setupGetDataTestEndpoint("action", test);
  setupGetDataTestEndpointError("action", 99, {
    status: 404,
    body: "No such test",
  });
  setupGetActionEndpointError(5, 403, "You can't see this action");
  setupGetDataTestEndpoint(
    "action",
    createMockActionTest({ id: SLOW_TEST_ID, action_id: 1 }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  if (runError) {
    setupRunDataTestEndpointError("action", test.id, runError);
  } else {
    setupRunDataTestEndpoint("action", test.id, {
      status: "passed",
      expectations: [],
      tables: {},
    });
  }

  return renderWithProviders(
    <Route
      path="/data-studio/actions/:actionId/tests/:testId"
      element={<ActionTestOverviewPage />}
    />,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
    },
  );
}

describe("ActionTestOverviewPage", () => {
  it("shows the test name with a breadcrumb back to the action tests", async () => {
    setup();

    expect(
      await screen.findAllByText("Refund marks only that order"),
    ).toHaveLength(2);
    expect(
      await screen.findByRole("link", { name: "Refund order" }),
    ).toHaveAttribute("href", "/data-studio/actions/1/tests");
  });

  it("selects the Overview tab", async () => {
    setup();

    expect(
      await screen.findByRole("tab", { name: "Overview" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("says not found when the test belongs to another action", async () => {
    setup({ test: createMockActionTest({ id: 2, action_id: 7 }) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByTestId("action-test-overview"),
    ).not.toBeInTheDocument();
  });

  it("says not found when the test id in the URL is not a number", async () => {
    setup({ initialRoute: "/data-studio/actions/1/tests/nope" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says not found without loading the test when the action id in the URL is not a number", async () => {
    setup({ initialRoute: "/data-studio/actions/nope/tests/2" });

    expect(await screen.findByText("Action not found.")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/ee/action-test/2")).toBe(
      false,
    );
  });

  it("disables running when the action's database is not in the database list", async () => {
    setup({
      action: createMockQueryAction({ id: 1, database_id: 99 }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("shows the error when the action can't be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioActionTest(5, 2) });

    expect(
      await screen.findByText("You can't see this action"),
    ).toBeInTheDocument();
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioActionTest(1, 99) });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ initialRoute: Urls.dataStudioActionTest(1, SLOW_TEST_ID) });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId("action-test-overview"),
    ).not.toBeInTheDocument();
  });

  it("says when the test has never run", async () => {
    setup();

    expect(
      await screen.findByText("This test hasn't been run before."),
    ).toBeInTheDocument();
  });

  it("shows a failed last run as failed and links to all runs", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        last_run: createMockDataTestRun({
          test_type: "action",
          status: "failed",
        }),
      }),
    });

    expect(await screen.findByText(/Last run failed/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "See all runs" })).toHaveAttribute(
      "href",
      "/data-studio/actions/1/tests/2/runs",
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      "/data-studio/actions/1/tests/2/runs",
    );
  });

  it("runs the test and reloads it", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/ee/action-test/2/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/action-test/2"),
      ).toHaveLength(2);
    });
  });

  it("reloads the test when its action is updated", async () => {
    const { store } = setup();
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await store.dispatch(
        actionApi.endpoints.updateAction.initiate({
          id: 1,
          name: "Refund an order",
        }),
      );
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/action-test/2", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("disables running for users who can't run native queries on the database", async () => {
    setup({ canRunNativeQueries: false });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("disables running when actions are disabled for the database", async () => {
    setup({ hasActionsEnabled: false });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("shows the values the action runs with", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        parameters: { order_id: 1, reason: "damaged", notify: null },
      }),
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    const orderId = within(parameters).getByRole("row", { name: /order_id/ });
    expect(within(orderId).getByText("1")).toBeInTheDocument();
    const reason = within(parameters).getByRole("row", { name: /reason/ });
    expect(within(reason).getByText("damaged")).toBeInTheDocument();
    const notify = within(parameters).getByRole("row", { name: /notify/ });
    expect(within(notify).getByText("null")).toBeInTheDocument();
  });

  it("names a value by the action's parameter when its key is the parameter's id or slug", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        parameters: { "7b6f2a3e": 1, reason: "damaged", unknown_key: true },
      }),
      actionParameters: [
        createMockActionParameter({
          id: "7b6f2a3e",
          name: "Order ID",
          slug: "order_id",
        }),
        createMockActionParameter({
          id: "c41d8f02",
          name: "Refund reason",
          slug: "reason",
        }),
      ],
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    const orderId = await within(parameters).findByRole("row", {
      name: /Order ID/,
    });
    expect(within(orderId).getByText("1")).toBeInTheDocument();
    const reason = within(parameters).getByRole("row", {
      name: /Refund reason/,
    });
    expect(within(reason).getByText("damaged")).toBeInTheDocument();
    const unknown = within(parameters).getByRole("row", {
      name: /unknown_key/,
    });
    expect(within(unknown).getByText("true")).toBeInTheDocument();
    expect(within(parameters).queryByText("7b6f2a3e")).not.toBeInTheDocument();
  });

  it("describes the Parameters section", async () => {
    setup();

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    expect(
      within(parameters).getByText(
        "The action runs with these values. A parameter left out takes its default.",
      ),
    ).toBeInTheDocument();
  });

  it("warns that a run can change real data", async () => {
    setup();

    expect(
      await screen.findByText(
        "Runs the action on the test data, then checks the test tables. The run is rolled back, but SQL that a rollback can't undo can still change real data.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/The real tables aren't touched/),
    ).not.toBeInTheDocument();
  });

  it("shows why the API refused a run", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message:
            "A test of a query that modifies tables needs a writable connection on the database.",
          "error-code": "action-test.shared-write-login",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText(
        "A test of a query that modifies tables needs a writable connection on the database.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Failed to run the test"),
    ).not.toBeInTheDocument();
  });

  it("says only that the run failed when the server breaks", async () => {
    setup({
      runError: { status: 500, body: { message: "NullPointerException" } },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText("Failed to run the test"),
    ).toBeInTheDocument();
    expect(screen.queryByText("NullPointerException")).not.toBeInTheDocument();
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

  it("tells a null value from text that could be mistaken for one", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        parameters: { notify: null, reason: "null", note: "", code: " a" },
      }),
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    const notify = within(parameters).getByRole("row", { name: /notify/ });
    expect(
      within(notify).getByTestId("null-parameter-value"),
    ).toHaveTextContent("null");
    const reason = within(parameters).getByRole("row", { name: /reason/ });
    expect(within(reason).getByText('"null"')).toBeInTheDocument();
    expect(
      within(reason).queryByTestId("null-parameter-value"),
    ).not.toBeInTheDocument();
    const note = within(parameters).getByRole("row", { name: /note/ });
    expect(within(note).getByText('""')).toBeInTheDocument();
    const code = within(parameters).getByRole("row", { name: /code/ });
    expect(within(code).getByText('" a"')).toBeInTheDocument();
  });

  it("names a value by the parameter with that id before one with that slug", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        parameters: { order_id: 7 },
      }),
      actionParameters: [
        createMockActionParameter({
          id: "c41d8f02",
          name: "Matched by slug",
          slug: "order_id",
        }),
        createMockActionParameter({
          id: "order_id",
          name: "Matched by id",
          slug: "other",
        }),
      ],
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    expect(
      await within(parameters).findByRole("row", { name: /Matched by id/ }),
    ).toBeInTheDocument();
    expect(
      within(parameters).queryByText("Matched by slug"),
    ).not.toBeInTheDocument();
  });

  it("reloads the test after a run that ends in an error", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message: "The action's query failed.",
          "error-code": "action-test.query-failed",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(await screen.findByTestId("toast-undo")).toHaveTextContent(
      "The action's query failed.",
    );
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/action-test/2"),
      ).toHaveLength(2);
    });
  });

  it("disables running for an archived action", async () => {
    setup({
      action: createMockQueryAction({
        id: 1,
        name: "Refund order",
        database_id: 1,
        archived: true,
      }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("disables running for a test of an action that is not a query action", async () => {
    setup({
      action: createMockImplicitQueryAction({
        id: 1,
        name: "Update order",
        database_id: 1,
      }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("says when the test sets no parameter values", async () => {
    setup({
      test: createMockActionTest({ id: 2, action_id: 1, parameters: null }),
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    expect(
      within(parameters).getByText("This test sets no parameter values."),
    ).toBeInTheDocument();
  });

  it("shows the rows that stand in for the tables the action's SQL names", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        inputs: [
          {
            table: { schema: "public", name: "orders" },
            ...createMockDataTestRowsData({
              columns: [
                { name: "id", cast_type: "integer" },
                { name: "status", cast_type: "text" },
              ],
              rows: [
                { id: 1, status: "paid" },
                { id: 2, status: "pending" },
              ],
            }),
          },
        ],
      }),
    });

    const inputs = await screen.findByRole("region", { name: "Inputs" });
    expect(
      within(inputs).getByText(
        "The action's SQL reads and writes this test data in place of the tables it names.",
      ),
    ).toBeInTheDocument();
    const orders = within(inputs).getByLabelText("public.orders");
    expect(within(orders).getByText("2 rows")).toBeInTheDocument();
    expect(within(orders).getByText("pending")).toBeInTheDocument();
  });

  it("shows the checks on the tables after the action runs", async () => {
    setup({
      test: createMockActionTest({
        id: 2,
        action_id: 1,
        expectations: [
          createMockDataTestEmptyExpectation({
            name: "only order 1 is refunded",
            sql: "SELECT * FROM public.orders WHERE id = 2 AND status = 'refunded'",
          }),
        ],
      }),
    });

    const checks = await screen.findByRole("region", { name: "Checks" });
    expect(
      within(checks).getByText("Checks on the tables after the action runs."),
    ).toBeInTheDocument();

    const empty = within(checks).getByLabelText("only order 1 is refunded");
    expect(
      within(empty).getByText("This query must return no rows"),
    ).toBeInTheDocument();
    expect(
      await within(empty).findByText(/status = 'refunded'/),
    ).toBeInTheDocument();
  });
});
