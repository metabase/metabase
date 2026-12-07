import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupGetCardTestEndpoint,
  setupGetCardTestEndpointError,
  setupGetCardTestEndpointWithResponse,
  setupListDataTestRunsEndpoint,
  setupRunCardTestEndpoint,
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
  createMockListDataTestRunsResponse,
} from "metabase-types/api/mocks";

import { CardTestRunsPage } from "./CardTestRunsPage";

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
  setupGetCardTestEndpointWithResponse(test.id, () => currentTest);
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

  return {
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

  it("opens a run from the keyboard", async () => {
    setup();
    await screen.findByRole("row", { name: /Ada Admin/ });

    screen.getByRole("treegrid", { name: "Test runs" }).focus();
    await userEvent.keyboard("{ArrowDown}{Enter}");

    expect(
      await screen.findByTestId("data-test-run-sidebar"),
    ).toBeInTheDocument();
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
