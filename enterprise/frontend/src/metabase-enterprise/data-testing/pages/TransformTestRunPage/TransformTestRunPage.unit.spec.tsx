import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestRunEndpoint,
  setupGetTransformEndpoint,
  setupGetTransformTestEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DataTestRunDetail,
  QueryTransformSource,
  TransformTestExpectationResult,
  User,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestRunDetail,
  createMockDataTestRunUser,
  createMockDatabase,
  createMockTransform,
  createMockTransformTest,
  createMockUser,
} from "metabase-types/api/mocks";

import { TransformTestRunPage } from "./TransformTestRunPage";

const QUERY_SOURCE: QueryTransformSource = {
  type: "query",
  query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
};

function createFailedRun(
  expectation: TransformTestExpectationResult,
): DataTestRunDetail {
  return createMockDataTestRunDetail({
    test_id: 2,
    status: "failed",
    result: { status: "failed", tables: {}, expectations: [expectation] },
  });
}

type SetupOpts = {
  run?: DataTestRunDetail;
  currentUser?: User;
  systemTimezone?: string;
};

function setup({
  run = createMockDataTestRunDetail(),
  currentUser = createMockUser(),
  systemTimezone = "UTC",
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({ id: 1, transforms_permissions: "write" }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupGetTransformEndpoint(
    createMockTransform({ id: 1, source: QUERY_SOURCE }),
  );
  setupGetTransformTestEndpoint(
    createMockTransformTest({ id: 2, transform_id: 1, name: "Refunds" }),
  );
  setupGetDataTestRunEndpoint(run);

  renderWithProviders(
    <Route
      path="/data-studio/transforms/:transformId/tests/:testId/runs/:runId"
      element={<TransformTestRunPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.dataTestRun(Urls.transformTest(1, 2), run.id),
      storeInitialState: {
        currentUser,
        settings: mockSettings({ "system-timezone": systemTimezone }),
      },
    },
  );
}

describe("TransformTestRunPage", () => {
  it("shows the failing expectations of a failed run with their rows", async () => {
    setup({
      run: createMockDataTestRunDetail({
        id: 7,
        test_id: 2,
        status: "failed",
        initiated_by_user: createMockDataTestRunUser({
          common_name: "Ada Admin",
        }),
        result: {
          status: "failed",
          tables: {},
          expectations: [
            {
              name: "revenue per customer",
              type: "equals",
              status: "failed",
              columns: [
                { name: "customer", database_type: "text" },
                { name: "revenue", database_type: "integer" },
              ],
              "row-counts": { actual: 1, expected: 2 },
              "extra-rows": [{ customer: "Ada", revenue: 120 }],
              "missing-rows": [{ customer: "Ada", revenue: 150 }],
              "cell-mismatches": [
                { column: "revenue", expected: 150, actual: 120 },
              ],
              truncated: 0,
            },
            {
              name: "no refunds",
              type: "empty",
              status: "failed",
              columns: [{ name: "refund_id", database_type: "integer" }],
              sample: [{ refund_id: 31 }],
              truncated: 4,
            },
            {
              name: "has a total",
              type: "empty",
              status: "error",
              error: {
                type: "expectation-failed",
                message: 'Column "total" not found',
              },
            },
            { name: "no nulls", type: "empty", status: "passed" },
          ],
        },
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });

    const equals = within(result).getByRole("group", {
      name: "revenue per customer",
    });
    expect(equals).toHaveTextContent("Failed");
    expect(
      within(equals).getByRole("link", { name: "revenue per customer" }),
    ).toHaveAttribute(
      "href",
      `${Urls.transformTest(1, 2)}#expectation-revenue%20per%20customer`,
    );
    expect(
      within(equals).getByText("Returned 1 row, expected 2"),
    ).toBeInTheDocument();
    expect(within(equals).getByText("customer")).toBeInTheDocument();
    const unexpected = within(equals).getByRole("row", { name: /Unexpected/ });
    expect(within(unexpected).getByText("Ada")).toBeInTheDocument();
    expect(within(unexpected).getByText("120")).toBeInTheDocument();
    const missing = within(equals).getByRole("row", { name: /Missing/ });
    expect(within(missing).getByText("150")).toBeInTheDocument();

    const empty = within(result).getByRole("group", { name: "no refunds" });
    expect(within(empty).getByText("Expected no rows")).toBeInTheDocument();
    expect(
      within(within(empty).getByRole("row", { name: /Unexpected/ })).getByText(
        "31",
      ),
    ).toBeInTheDocument();
    expect(
      within(empty).getByText("Some rows are not shown."),
    ).toBeInTheDocument();

    const errored = within(result).getByRole("group", { name: "has a total" });
    expect(errored).toHaveTextContent("Error");
    expect(
      await within(errored).findByDisplayValue('Column "total" not found'),
    ).toBeInTheDocument();

    const passed = within(result).getByRole("group", { name: "no nulls" });
    expect(passed).toHaveTextContent("Passed");
    expect(within(passed).queryByRole("row")).not.toBeInTheDocument();

    const info = screen.getByRole("region", { name: "Info" });
    expect(
      within(info).getByRole("group", { name: "Status" }),
    ).toHaveTextContent("Failed");
    expect(
      within(info).getByRole("group", { name: "Run by" }),
    ).toHaveTextContent("Ada Admin");
  });

  it("is a page of its own, with the run in the title and the breadcrumbs", async () => {
    setup({
      run: createMockDataTestRunDetail({
        id: 7,
        test_id: 2,
        start_time: "2026-01-01T00:00:00Z",
      }),
    });

    const header = await screen.findByTestId("transform-test-header");
    const breadcrumbs = within(header).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Refunds" }),
    ).toHaveAttribute("href", Urls.transformTest(1, 2));
    expect(
      within(breadcrumbs).getByRole("link", { name: "Runs" }),
    ).toHaveAttribute("href", Urls.transformTestRuns(1, 2));
    expect(within(breadcrumbs).getByText(/Run from/)).toBeInTheDocument();
    expect(within(header).getAllByText(/Run from/)).toHaveLength(2);
    expect(
      within(header).queryByRole("link", { name: "Overview" }),
    ).not.toBeInTheDocument();
  });

  it("shows why a run was refused", async () => {
    setup({
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "error",
        result: {
          message: "The query under test failed to run: no such table",
          "error-code": "transform-test.query-failed",
        },
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText(
        "The query under test failed to run: no such table",
      ),
    ).toBeInTheDocument();
  });

  it("says so when a run has no stored result", async () => {
    setup({
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "failed",
        result: null,
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText("This run has no stored result."),
    ).toBeInTheDocument();
    expect(
      within(screen.getByRole("region", { name: "Info" })).getByRole("group", {
        name: "Status",
      }),
    ).toHaveTextContent("Failed");
  });

  it("says who can see the result when the viewer cannot", async () => {
    setup({
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "failed",
        result: null,
        can_read_result: false,
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText(
        "You don't have permission to see the result of this run.",
      ),
    ).toBeInTheDocument();
  });

  it("does not show the run of another test", async () => {
    setup({ run: createMockDataTestRunDetail({ test_id: 3 }) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();
  });

  it.each([
    { description: "named kind", column: "kind" },
    { description: "with an empty name", column: "" },
  ])("labels the rows of a result with a column $description", async (opts) => {
    setup({
      run: createFailedRun({
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: opts.column, database_type: "integer" }],
        sample: [{ [opts.column]: 31 }],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "no refunds",
    });
    const row = within(expectation).getByRole("row", { name: /Unexpected/ });
    expect(within(row).getByText("31")).toBeInTheDocument();
  });

  it.each([
    { description: "a trailing space", actual: "paid ", shown: "paid" },
    { description: "NULL and the text null", actual: null, shown: "null" },
  ])(
    "shows values that differ by $description differently",
    async ({ actual, shown }) => {
      setup({
        run: createFailedRun({
          name: "order status",
          type: "equals",
          status: "failed",
          columns: [{ name: "status", database_type: "text" }],
          "row-counts": { actual: 1, expected: 1 },
          "extra-rows": [{ status: actual }],
          "missing-rows": [{ status: shown }],
          "cell-mismatches": [{ column: "status", expected: shown, actual }],
          truncated: 0,
        }),
      });

      expect(
        await screen.findByRole("row", { name: /Unexpected/ }),
      ).toBeInTheDocument();
      expect(screen.getByRole("row", { name: /Missing/ })).toBeInTheDocument();
      expect(screen.queryAllByText(shown)).not.toHaveLength(2);
    },
  );

  it("shows the row counts of a result stored without its rows", async () => {
    setup({
      run: createFailedRun({
        name: "all orders",
        type: "equals",
        status: "failed",
        columns: [{ name: "id", database_type: "integer" }],
        "row-counts": { actual: 5000, expected: 1 },
        "extra-rows": [],
        "missing-rows": [],
        "cell-mismatches": [],
        truncated: 51,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "all orders",
    });
    expect(
      within(expectation).getByText("Returned 5000 rows, expected 1"),
    ).toBeInTheDocument();
  });

  it("does not give the truncated count as the number of rows left out", async () => {
    setup({
      run: createFailedRun({
        name: "all orders",
        type: "equals",
        status: "failed",
        columns: [{ name: "id", database_type: "integer" }],
        "row-counts": { actual: 5000, expected: 1 },
        "extra-rows": Array.from({ length: 50 }, (_, index) => ({ id: index })),
        "missing-rows": [],
        "cell-mismatches": [],
        truncated: 1,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "all orders",
    });
    expect(
      within(expectation).getByText("Returned 5000 rows, expected 1"),
    ).toBeInTheDocument();
    expect(
      within(expectation).queryByText(/\b1 more row\b/),
    ).not.toBeInTheDocument();
  });

  it("shows the times of the run in the report timezone, as the runs list does", async () => {
    const run = createMockDataTestRunDetail({
      test_id: 2,
      start_time: "2026-01-01T20:00:00Z",
      end_time: "2026-01-01T20:05:00Z",
    });
    setup({ run, systemTimezone: "Asia/Tokyo" });

    const info = await screen.findByRole("region", { name: "Info" });
    expect(
      within(info).getByRole("group", { name: "Started at" }),
    ).toHaveTextContent("Jan 2, 2026 5:00 AM");
    expect(
      within(info).getByRole("group", { name: "Ended at" }),
    ).toHaveTextContent("Jan 2, 2026 5:05 AM");
    expect(
      within(screen.getByTestId("transform-test-header")).getAllByText(
        "Run from Jan 2, 2026 5:00 AM",
      ),
    ).toHaveLength(2);
  });

  it("does not say that the person who started the run can see its result when they cannot", async () => {
    setup({
      currentUser: createMockUser({ id: 5 }),
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "failed",
        initiated_by: 5,
        initiated_by_user: createMockDataTestRunUser({ id: 5 }),
        result: null,
        can_read_result: false,
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).queryByText(/Only the person who started this run/),
    ).not.toBeInTheDocument();
  });

  it("does not show the run of a test of another type with the same id", async () => {
    setup({
      run: createMockDataTestRunDetail({ test_id: 2, test_type: "card" }),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("shows the result when a run in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    let run = createMockDataTestRunDetail({ test_id: 2, status: "started" });
    fetchMock.get(`path:/api/ee/data-test-run/${run.id}`, () => run);
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    run = { ...run, status: "failed" };
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();
    jest.useRealTimers();
  });

  it("shows the error when the run can't be loaded", async () => {
    const run = createMockDataTestRunDetail({ test_id: 2 });
    fetchMock.get(`path:/api/ee/data-test-run/${run.id}`, {
      status: 404,
      body: "No such run",
    });
    setup({ run });

    expect(await screen.findByText("No such run")).toBeInTheDocument();
  });
});
