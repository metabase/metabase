import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupDeleteDataTestEndpoint,
  setupGetCardEndpoint,
  setupGetCardEndpointError,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupGetDataTestEndpointWithResponse,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { cardApi } from "metabase/api";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type { CardTest } from "metabase-types/api";
import {
  createMockCard,
  createMockCardTest,
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { CardTestOverviewPage } from "./CardTestOverviewPage";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_CARD_ID = 5;
const SLOW_CARD_TEST_ID = 97;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  test?: CardTest;
  initialRoute?: string;
  runError?: {
    status: number;
    body: { message: string; "error-code": string };
  };
  isTransformsMeterLocked?: boolean;
  canWriteCard?: boolean;
};

function setup({
  test = createMockCardTest({
    id: 2,
    card_id: 1,
    name: "Revenue ignores refunds",
  }),
  initialRoute = Urls.dataStudioMetricTest(1, test.id),
  runError,
  isTransformsMeterLocked = false,
  canWriteCard = true,
}: SetupOpts = {}) {
  let currentTest = test;
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupCardEndpoints(
    createMockCard({
      id: 1,
      type: "metric",
      name: "Revenue",
      database_id: 1,
      can_write: canWriteCard,
    }),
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
  setupGetCardEndpoint(
    SLOW_CARD_ID,
    createMockCard({ id: SLOW_CARD_ID, type: "metric", name: "Churn" }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupGetDataTestEndpoint(
    "card",
    createMockCardTest({
      id: SLOW_CARD_TEST_ID,
      card_id: SLOW_CARD_ID,
      name: "Churn counts cancellations",
    }),
  );
  if (runError) {
    setupRunDataTestEndpointError("card", test.id, runError);
  } else {
    setupRunDataTestEndpoint("card", test.id, {
      status: "passed",
      expectations: [],
      tables: {},
    });
  }

  const view = renderWithProviders(
    <Route
      path="/data-studio/library/metrics/:cardId/tests/:testId"
      element={<CardTestOverviewPage />}
    />,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: createMockState({
        settings: mockSettings({
          "transforms-meter-locked": isTransformsMeterLocked,
        }),
      }),
    },
  );

  return {
    ...view,
    setTest: (test: CardTest) => {
      currentTest = test;
    },
  };
}

describe("CardTestOverviewPage", () => {
  it("shows the test name with a breadcrumb back to the metric tests", async () => {
    setup();

    expect(await screen.findAllByText("Revenue ignores refunds")).toHaveLength(
      2,
    );
    expect(
      await screen.findByRole("link", { name: "Revenue" }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTestList(1));
  });

  it("selects the Overview tab on a URL that carries the metric name", async () => {
    setup({ initialRoute: "/data-studio/library/metrics/1-revenue/tests/2" });

    expect(
      await screen.findByRole("tab", { name: "Overview" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("says not found when the test belongs to another metric", async () => {
    setup({ test: createMockCardTest({ id: 2, card_id: 7 }) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(screen.queryByTestId("card-test-overview")).not.toBeInTheDocument();
  });

  it("says not found when the test id in the URL is not a number", async () => {
    setup({ initialRoute: "/data-studio/library/metrics/1/tests/nope" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says not found without loading the test when the metric id in the URL is not a number", async () => {
    setup({ initialRoute: "/data-studio/library/metrics/nope/tests/2" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/ee/card-test/2")).toBe(
      false,
    );
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioMetricTest(1, MISSING_TEST_ID) });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it("shows the error when the metric can't be loaded", async () => {
    setupGetCardEndpointError(5, {
      status: 403,
      message: "You can't see this metric",
    });
    setup({
      test: createMockCardTest({ id: 2, card_id: 5 }),
      initialRoute: Urls.dataStudioMetricTest(5, 2),
    });

    expect(
      await screen.findByText("You can't see this metric"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("card-test-overview")).not.toBeInTheDocument();
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ initialRoute: Urls.dataStudioMetricTest(1, SLOW_TEST_ID) });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("card-test-overview")).not.toBeInTheDocument();
  });

  it("shows a loading indicator, not the previous test, while another test of the metric loads", async () => {
    const { router } = setup();
    expect(
      await screen.findAllByText("Revenue ignores refunds"),
    ).not.toHaveLength(0);

    act(() => {
      router?.navigate(Urls.dataStudioMetricTest(1, SLOW_TEST_ID));
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByText("Revenue ignores refunds"),
    ).not.toBeInTheDocument();
  });

  it("shows a test of another metric with that metric, not the previous one, when the metric loads after the test", async () => {
    const { router } = setup();
    expect(await screen.findByRole("link", { name: "Revenue" })).toBeVisible();

    act(() => {
      router?.navigate(
        Urls.dataStudioMetricTest(SLOW_CARD_ID, SLOW_CARD_TEST_ID),
      );
    });

    expect(
      await screen.findAllByText("Churn counts cancellations"),
    ).not.toHaveLength(0);
    expect(
      screen.queryByRole("link", { name: "Revenue" }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Churn" })).toBeInTheDocument();
  });

  it("says when the test has never run", async () => {
    setup();

    expect(
      await screen.findByText("This test hasn't been run before."),
    ).toBeInTheDocument();
  });

  it("shows a failed last run as failed and links to all runs", async () => {
    setup({
      test: createMockCardTest({
        id: 2,
        card_id: 1,
        last_run: createMockDataTestRun({
          test_type: "card",
          status: "failed",
        }),
      }),
    });

    expect(await screen.findByText(/Last run failed/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "See all runs" })).toHaveAttribute(
      "href",
      Urls.dataStudioMetricTestRuns(1, 2),
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.dataStudioMetricTestRuns(1, 2),
    );
  });

  it("runs the test and reloads it", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_trigger_manual_run",
      event_detail: "card",
      target_id: 2,
      triggered_from: "test_overview",
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/ee/card-test/2/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test/2"),
      ).toHaveLength(2);
    });
  });

  it("reloads the test when its metric is updated", async () => {
    const { store } = setup();
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await store.dispatch(
        cardApi.endpoints.updateCard.initiate({ id: 1, name: "Net revenue" }),
      );
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test/2", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("reloads the test after a run that ends in an error", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message: "A test input could not be created.",
          "error-code": "card-test.setup-failed",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(await screen.findByTestId("toast-undo")).toBeInTheDocument();
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test/2"),
      ).toHaveLength(2);
    });
  });

  it("shows the reason why a run was refused", async () => {
    setup({
      runError: {
        status: 400,
        body: {
          message: "Add an input for public.customers.",
          "error-code": "card-test.missing-inputs",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(await screen.findByTestId("toast-undo")).toHaveTextContent(
      "Add an input for public.customers.",
    );
  });

  it("lets users run the test when the transform runs of a trial are used up", async () => {
    setup({ isTransformsMeterLocked: true });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeEnabled();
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

      const callCount = fetchMock.callHistory.calls(
        "path:/api/ee/card-test/2",
      ).length;
      await act(async () => {
        await jest.advanceTimersByTimeAsync(3 * POLLING_INTERVAL);
      });
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test/2"),
      ).toHaveLength(callCount);
    } finally {
      jest.useRealTimers();
    }
  });

  it("disables running for users who can't run the test", async () => {
    setup({
      test: createMockCardTest({ id: 2, card_id: 1, can_run: false }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("links to editing and deleting the test from the test menu", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "Test options" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: /Edit test/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestEdit(Urls.dataStudioMetricTest(1, 2)),
    );
    expect(
      screen.getByRole("menuitem", { name: /Delete test/ }),
    ).toBeInTheDocument();
  });

  it("deletes the test from the test menu and goes back to the metric tests", async () => {
    const { router } = setup();
    setupDeleteDataTestEndpoint("card", 2);

    await userEvent.click(
      await screen.findByRole("button", { name: "Test options" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Delete test/ }),
    );
    const modal = await screen.findByRole("dialog", {
      name: "Delete Revenue ignores refunds?",
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete" }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.dataStudioMetricTestList(1)),
    );
    expect(
      fetchMock.callHistory.called("path:/api/ee/card-test/2", {
        method: "DELETE",
      }),
    ).toBe(true);
  });

  it("doesn't offer to edit tests of a metric the user can't edit", async () => {
    setup({ canWriteCard: false });

    expect(
      await screen.findByRole("link", { name: "Revenue" }),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(fetchMock.callHistory.called("path:/api/database")).toBe(true),
    );
    expect(
      screen.queryByRole("button", { name: "Test options" }),
    ).not.toBeInTheDocument();
  });

  it("shows the rows that stand in for the input tables", async () => {
    setup({
      test: createMockCardTest({
        id: 2,
        card_id: 1,
        inputs: [
          {
            table: { schema: "public", name: "orders" },
            ...createMockDataTestRowsData({
              columns: [
                { name: "status", cast_type: "text" },
                { name: "total", cast_type: "numeric" },
              ],
              rows: [
                { status: "paid", total: 10 },
                { status: "refunded", total: 100 },
              ],
            }),
          },
        ],
      }),
    });

    const inputs = await screen.findByRole("region", { name: "Inputs" });
    expect(
      within(inputs).getByText(
        "The query reads this test data instead of the real tables.",
      ),
    ).toBeInTheDocument();
    const orders = within(inputs).getByLabelText("public.orders");
    expect(within(orders).getByText("2 rows")).toBeInTheDocument();
    expect(within(orders).getByText("refunded")).toBeInTheDocument();
  });

  it("shows the checks on the rows the query returns", async () => {
    setup({
      test: createMockCardTest({
        id: 2,
        card_id: 1,
        expectations: [
          createMockDataTestEqualsExpectation({
            name: "only paid orders count",
            columns: [{ name: "revenue", cast_type: "numeric" }],
            rows: [{ revenue: 10 }],
          }),
          createMockDataTestEmptyExpectation({
            name: "no negative revenue",
            sql: "SELECT * FROM {{output}} WHERE revenue < 0",
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    expect(
      within(output).getByText("Checks on the rows the query returns."),
    ).toBeInTheDocument();

    const equals = within(output).getByLabelText("only paid orders count");
    expect(
      within(equals).getByText("Must hold exactly these rows"),
    ).toBeInTheDocument();
    expect(within(equals).getByText("10")).toBeInTheDocument();

    const empty = within(output).getByLabelText("no negative revenue");
    expect(
      await within(empty).findByText(/WHERE revenue < 0/),
    ).toBeInTheDocument();
  });
});
