import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
} from "__support__/server-mocks";
import type { MockResponse } from "__support__/server-mocks/types";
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
import { defer } from "metabase/utils/promise";
import type { DataTestRunDetail } from "metabase-types/api";
import {
  createMockCard,
  createMockCardTest,
  createMockCollection,
  createMockDataTestRunDetail,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { CardTestRunPage } from "./CardTestRunPage";

const RUN = createMockDataTestRunDetail({
  id: 7,
  test_type: "card",
  test_id: 2,
  status: "failed",
  result: {
    status: "failed",
    tables: {},
    expectations: [
      {
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: [{ refund_id: 31 }],
        truncated: 0,
      },
    ],
  },
});

const SLOW_RUN = createMockDataTestRunDetail({
  id: 9,
  test_type: "card",
  test_id: 2,
  status: "passed",
  result: { status: "passed", tables: {}, expectations: [] },
});
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  run?: DataTestRunDetail;
  runResponse?: MockResponse<DataTestRunDetail>;
  runError?: { status: number; body: string };
};

function setup({ run = RUN, runResponse = run, runError }: SetupOpts = {}) {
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
  setupGetDataTestEndpoint(
    "card",
    createMockCardTest({ id: 2, card_id: 1, name: "Refunds" }),
  );
  if (runError !== undefined) {
    setupGetDataTestRunEndpointWithError(run.id, runError);
  } else {
    setupGetDataTestRunEndpoint(run, runResponse);
  }
  setupGetDataTestRunEndpoint(SLOW_RUN, SLOW_RUN, {
    delay: SLOW_RESPONSE_DELAY,
  });

  return renderWithProviders(
    <Route
      path="/data-studio/library/metrics/:cardId/tests/:testId/runs/:runId"
      element={<CardTestRunPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.dataTestRun(
        Urls.dataStudioMetricTest({ id: 1 }, 2),
        run.id,
      ),
    },
  );
}

describe("CardTestRunPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("shows the stored result of a run of the card test", async () => {
    setup();

    const result = await screen.findByRole("region", { name: "Result" });
    const expectation = within(result).getByRole("group", {
      name: "no refunds",
    });
    expect(expectation).toHaveTextContent("Failed");
    expect(
      within(
        within(expectation).getByRole("row", { name: /Unexpected/ }),
      ).getByText("31"),
    ).toBeInTheDocument();
  });

  it("links back to the runs of the test and to the metric", async () => {
    setup();

    const breadcrumbs = within(
      await screen.findByTestId("card-test-header"),
    ).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioMetricTestRuns({ id: 1, name: "Revenue" }, 2),
    );
    const page = screen.getByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioMetric({ id: 1, name: "Revenue" }),
    );
  });

  it("shows the run in the title and links the breadcrumbs to the test and its runs", async () => {
    setup();

    const header = await screen.findByTestId("card-test-header");
    const breadcrumbs = within(header).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Refunds" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioMetricTest({ id: 1, name: "Revenue" }, 2),
    );
    expect(
      within(breadcrumbs).getByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioMetricTestRuns({ id: 1, name: "Revenue" }, 2),
    );
    expect(within(breadcrumbs).getByText(/^Run from /)).toBeInTheDocument();
    expect(within(header).getAllByText(/^Run from /)).toHaveLength(2);
  });

  it("shows no tabs on the run page", async () => {
    setup();

    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("card-test-header")).getAllByText(/Run from/),
    ).toHaveLength(2);
    expect(screen.queryAllByRole("tab")).toHaveLength(0);
  });

  it.each([
    { description: "another test", test_type: "card" as const, test_id: 3 },
    {
      description: "a test of another type",
      test_type: "transform" as const,
      test_id: 2,
    },
  ])(
    "shows no title or breadcrumb of a run of $description",
    async ({ test_type, test_id }) => {
      setup({
        run: createMockDataTestRunDetail({ id: 8, test_type, test_id }),
      });

      expect(await screen.findByText("Not found.")).toBeInTheDocument();
      expect(screen.queryAllByText(/Run from/)).toHaveLength(0);
    },
  );

  it("shows that the page is loading until the run has loaded", async () => {
    const response = defer<DataTestRunDetail>();
    setup({ runResponse: () => response.promise });

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/data-test-run/${RUN.id}`),
      ).toHaveLength(1),
    );
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();

    response.resolve(RUN);
    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("shows a loading indicator, not the previous run, while another run of the test loads", async () => {
    const { router } = setup();
    expect(
      await screen.findByRole("group", { name: "no refunds" }),
    ).toBeInTheDocument();

    act(() => {
      router?.navigate(
        Urls.dataTestRun(Urls.dataStudioMetricTest({ id: 1 }, 2), SLOW_RUN.id),
      );
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("group", { name: "no refunds" }),
    ).not.toBeInTheDocument();
  });

  it("shows the error when the run can't be loaded", async () => {
    setup({ runError: { status: 404, body: "No such run" } });

    expect(await screen.findByText("No such run")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();
  });

  it("says so when a run has no stored result", async () => {
    setup({ run: { ...RUN, result: null } });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText("This run has no stored result."),
    ).toBeInTheDocument();
  });

  it("shows the error and not the run when a poll of a run in progress fails", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    setup({ run: { ...RUN, status: "started", result: null } });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetDataTestRunEndpointWithError(RUN.id, {
      status: 404,
      body: "No such run",
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(await screen.findByText("No such run")).toBeInTheDocument();
    expect(
      screen.queryByText("This run is still in progress."),
    ).not.toBeInTheDocument();
  });
});
