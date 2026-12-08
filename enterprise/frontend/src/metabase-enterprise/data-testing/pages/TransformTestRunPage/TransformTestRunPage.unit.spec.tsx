import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
  setupGetTransformEndpoint,
  setupGetTransformTestEndpoint,
} from "__support__/server-mocks";
import type { MockResponse } from "__support__/server-mocks/types";
import { mockSettings } from "__support__/settings";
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

const RUN_PATH = "path:/api/ee/data-test-run/7";

function getRunRequests() {
  return fetchMock.callHistory.calls(RUN_PATH, { method: "GET" });
}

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
  runResponse?: MockResponse<DataTestRunDetail>;
  runError?: { status: number; body: string };
  currentUser?: User;
  systemTimezone?: string;
  initialRoute?: string;
};

function setup({
  run = createMockDataTestRunDetail(),
  runResponse = run,
  runError,
  currentUser = createMockUser(),
  systemTimezone = "UTC",
  initialRoute = Urls.dataTestRun(Urls.transformTest(1, 2), run.id),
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
  if (runError !== undefined) {
    setupGetDataTestRunEndpointWithError(run.id, runError);
  } else {
    setupGetDataTestRunEndpoint(run, runResponse);
  }

  return renderWithProviders(
    <Route
      path="/data-studio/transforms/:transformId/tests/:testId/runs/:runId"
      element={<TransformTestRunPage />}
    />,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: {
        currentUser,
        settings: mockSettings({ "system-timezone": systemTimezone }),
      },
    },
  );
}

describe("TransformTestRunPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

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
      await within(result).findByText(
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

  it("says that the viewer may not see the result", async () => {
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
    {
      description: "a trailing space",
      actual: "paid ",
      shown: "paid",
      actualText: '"paid "',
      shownText: "paid",
    },
    {
      description: "NULL and the text null",
      actual: null,
      shown: "null",
      actualText: "null",
      shownText: '"null"',
    },
  ])(
    "shows values that differ by $description differently",
    async ({ actual, shown, actualText, shownText }) => {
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

      const unexpected = await screen.findByRole("row", { name: /Unexpected/ });
      expect(within(unexpected).getByText(actualText)).toBeInTheDocument();
      const missing = screen.getByRole("row", { name: /Missing/ });
      expect(within(missing).getByText(shownText)).toBeInTheDocument();
    },
  );

  it("says that some rows are not shown, without a count, when the result is truncated", async () => {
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
      within(expectation).getByText("Some rows are not shown."),
    ).toBeInTheDocument();
  });

  it("shows the times of the run in the system timezone, as the runs list does", async () => {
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

  it("does not show the run of a test of another type with the same id", async () => {
    setup({
      run: createMockDataTestRunDetail({ test_id: 2, test_type: "card" }),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("stops saying that the run is in progress when the run ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    let run = createMockDataTestRunDetail({ test_id: 2, status: "started" });
    setup({ run, runResponse: () => run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    run = { ...run, status: "failed" };
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("This run is still in progress."),
    ).not.toBeInTheDocument();
  });

  it("shows the error when the run can't be loaded", async () => {
    setup({
      run: createMockDataTestRunDetail({ test_id: 2 }),
      runError: { status: 404, body: "No such run" },
    });

    expect(await screen.findByText("No such run")).toBeInTheDocument();
  });

  it.each([
    {
      description: "another test",
      test_type: "transform" as const,
      test_id: 3,
    },
    {
      description: "a test of another type",
      test_type: "card" as const,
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

  it("says that the run is not found when its id in the URL is not a number", async () => {
    setup({ initialRoute: `${Urls.transformTest(1, 2)}/runs/abc` });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("shows the permission message and not the result when the viewer cannot read a result that the response holds", async () => {
    setup({ run: createRunWithSecretResult({ can_read_result: false }) });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText(
        "You don't have permission to see the result of this run.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("secret expectation")).not.toBeInTheDocument();
    expect(screen.queryByText("123-45-6789")).not.toBeInTheDocument();
  });

  it("shows a result that the viewer can read", async () => {
    setup({ run: createRunWithSecretResult({ can_read_result: true }) });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByRole("group", { name: "secret expectation" }),
    ).toBeInTheDocument();
    expect(within(result).getByText("123-45-6789")).toBeInTheDocument();
    expect(
      within(result).queryByText(
        "You don't have permission to see the result of this run.",
      ),
    ).not.toBeInTheDocument();
  });

  it("names the columns that differ", async () => {
    setup({
      run: createFailedRun({
        name: "revenue per customer",
        type: "equals",
        status: "failed",
        columns: [
          { name: "customer", database_type: "text" },
          { name: "revenue", database_type: "integer" },
          { name: "region", database_type: "text" },
        ],
        "row-counts": { actual: 1, expected: 1 },
        "extra-rows": [{ customer: "Ada", revenue: 120, region: "EU" }],
        "missing-rows": [{ customer: "Ada", revenue: 150, region: "US" }],
        "cell-mismatches": [
          { column: "revenue", expected: 150, actual: 120 },
          { column: "region", expected: "US", actual: "EU" },
        ],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "revenue per customer",
    });
    expect(
      within(expectation).getByText("Columns that differ: revenue, region"),
    ).toBeInTheDocument();
  });

  it("shows the row counts of a failed expectation and not of a passed one", async () => {
    setup({
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "failed",
        result: {
          status: "failed",
          tables: {},
          expectations: [
            {
              name: "all orders",
              type: "equals",
              status: "failed",
              columns: [{ name: "id", database_type: "integer" }],
              "row-counts": { actual: 3, expected: 2 },
              "extra-rows": [{ id: 3 }],
              "missing-rows": [],
              "cell-mismatches": [],
              truncated: 0,
            },
            {
              name: "all customers",
              type: "equals",
              status: "passed",
              columns: [{ name: "id", database_type: "integer" }],
              "row-counts": { actual: 4, expected: 4 },
              "extra-rows": [],
              "missing-rows": [],
              "cell-mismatches": [],
              truncated: 0,
            },
          ],
        },
      }),
    });

    const failed = await screen.findByRole("group", { name: "all orders" });
    expect(
      within(failed).getByText("Returned 3 rows, expected 2"),
    ).toBeInTheDocument();
    const passed = screen.getByRole("group", { name: "all customers" });
    expect(passed).toHaveTextContent("Passed");
    expect(within(passed).queryByText(/Returned/)).not.toBeInTheDocument();
  });

  it("says that some rows are not shown when a result with rows was truncated", async () => {
    setup({
      run: createFailedRun({
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: [{ refund_id: 31 }, { refund_id: 32 }],
        truncated: 3,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "no refunds",
    });
    expect(
      within(expectation).getByText("Some rows are not shown."),
    ).toBeInTheDocument();
  });

  it("shows an empty text as quotes, so that it differs from NULL", async () => {
    setup({
      run: createFailedRun({
        name: "order status",
        type: "equals",
        status: "failed",
        columns: [{ name: "status", database_type: "text" }],
        "row-counts": { actual: 1, expected: 1 },
        "extra-rows": [{ status: "" }],
        "missing-rows": [{ status: null }],
        "cell-mismatches": [{ column: "status", expected: null, actual: "" }],
        truncated: 0,
      }),
    });

    const unexpected = await screen.findByRole("row", { name: /Unexpected/ });
    expect(within(unexpected).getByText('""')).toBeInTheDocument();
    const missing = screen.getByRole("row", { name: /Missing/ });
    expect(within(missing).getByText("null")).toBeInTheDocument();
    expect(within(missing).queryByText('""')).not.toBeInTheDocument();
  });

  it("shows no tabs on the run page", async () => {
    setup({ run: createMockDataTestRunDetail({ test_id: 2 }) });

    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("transform-test-header")).getAllByText(
        /Run from/,
      ),
    ).toHaveLength(2);
    expect(screen.queryAllByRole("tab")).toHaveLength(0);
  });

  it("links an expectation whose name holds an unpaired surrogate", async () => {
    setup({
      run: createFailedRun({
        name: "broken \uD800 name",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: [{ refund_id: 31 }],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "broken \uD800 name",
    });
    expect(
      within(expectation).getByRole("link", { name: "broken \uD800 name" }),
    ).toHaveAttribute(
      "href",
      `${Urls.transformTest(1, 2)}#expectation-broken%20%EF%BF%BD%20name`,
    );
  });

  it("says that rows are not shown when the rows of a failed expectation were removed", async () => {
    setup({
      run: createFailedRun({
        name: "all orders",
        type: "equals",
        status: "failed",
        columns: [{ name: "id", database_type: "integer" }],
        "row-counts": { actual: 7, expected: 3 },
        "extra-rows": [],
        "missing-rows": [],
        "cell-mismatches": [],
        truncated: 7,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "all orders",
    });
    expect(expectation).toHaveTextContent("Failed");
    expect(within(expectation).queryByRole("row")).not.toBeInTheDocument();
    expect(
      within(expectation).getByText("Some rows are not shown."),
    ).toBeInTheDocument();
  });

  it("shows integers above 2^53, which arrive as text, digit for digit", async () => {
    setup({
      run: createFailedRun({
        name: "order ids",
        type: "equals",
        status: "failed",
        columns: [{ name: "id", database_type: "int8" }],
        "row-counts": { actual: 1, expected: 1 },
        "extra-rows": [{ id: "9007199254740993" }],
        "missing-rows": [{ id: "9007199254740992" }],
        "cell-mismatches": [
          {
            column: "id",
            expected: "9007199254740992",
            actual: "9007199254740993",
          },
        ],
        truncated: 0,
      }),
    });

    const missing = await screen.findByRole("row", { name: /Missing/ });
    expect(within(missing).getByText("9007199254740992")).toBeInTheDocument();
    const unexpected = screen.getByRole("row", { name: /Unexpected/ });
    expect(
      within(unexpected).getByText("9007199254740993"),
    ).toBeInTheDocument();
  });

  it("shows the error and not the run when a poll of a run in progress fails", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const run = createMockDataTestRunDetail({
      id: 7,
      test_id: 2,
      status: "started",
    });
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();
    expect(screen.queryByText("No such run")).not.toBeInTheDocument();

    setupGetDataTestRunEndpointWithError(run.id, {
      status: 404,
      body: "No such run",
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    await waitFor(() => expect(getRunRequests()).toHaveLength(2));

    expect(await screen.findByText("No such run")).toBeInTheDocument();
    expect(
      screen.queryByText("This run is still in progress."),
    ).not.toBeInTheDocument();
    expect(screen.queryAllByText(/Run from/)).toHaveLength(0);
  });

  it("stops asking for a run in progress once the server answers that it is not found", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const run = createMockDataTestRunDetail({
      id: 7,
      test_id: 2,
      status: "started",
    });
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetDataTestRunEndpointWithError(run.id, {
      status: 404,
      body: "No such run",
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    expect(await screen.findByText("No such run")).toBeInTheDocument();
    const requestsAtTheError = getRunRequests().length;

    await act(async () => {
      await jest.advanceTimersByTimeAsync(POLLING_INTERVAL * 3);
    });

    expect(getRunRequests()).toHaveLength(requestsAtTheError);
  });

  it("shows a run in progress again when a poll succeeds after a failed one", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const run = createMockDataTestRunDetail({
      id: 7,
      test_id: 2,
      status: "started",
    });
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetDataTestRunEndpointWithError(run.id, {
      status: 500,
      body: "Server is restarting",
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    expect(await screen.findByText("Server is restarting")).toBeInTheDocument();

    setupGetDataTestRunEndpoint({ ...run, status: "failed" });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Server is restarting")).not.toBeInTheDocument();
  });

  it("asks for the run again when its page is opened again", async () => {
    const run = createMockDataTestRunDetail({
      id: 7,
      test_id: 2,
      status: "failed",
      result: null,
    });
    const otherRun = createMockDataTestRunDetail({
      id: 8,
      test_id: 2,
      status: "failed",
      can_read_result: false,
    });
    setupGetDataTestRunEndpoint(otherRun);
    const { router } = setup({ run });
    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();

    act(() => router?.navigate(Urls.dataTestRun(Urls.transformTest(1, 2), 8)));
    expect(
      await screen.findByText(
        "You don't have permission to see the result of this run.",
      ),
    ).toBeInTheDocument();
    expect(getRunRequests()).toHaveLength(1);

    act(() => router?.navigate(Urls.dataTestRun(Urls.transformTest(1, 2), 7)));
    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();
    await waitFor(() => expect(getRunRequests()).toHaveLength(2));
  });

  it("shows that the page is loading until the run has loaded", async () => {
    const run = createMockDataTestRunDetail({ id: 7, test_id: 2 });
    const response = defer<DataTestRunDetail>();
    setup({ run, runResponse: () => response.promise });

    await waitFor(() => expect(getRunRequests()).toHaveLength(1));
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();

    response.resolve(run);
    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it.each([
    {
      description:
        "says that there may be more rows for an empty result with a full sample and no truncated count",
      sampleSize: 50,
      isNoteShown: true,
    },
    {
      description:
        "does not say that there may be more rows for an empty result whose sample is not full",
      sampleSize: 49,
      isNoteShown: false,
    },
  ])("$description", async ({ sampleSize, isNoteShown }) => {
    setup({
      run: createFailedRun({
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: Array.from({ length: sampleSize }, (_, index) => ({
          refund_id: index,
        })),
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "no refunds",
    });
    expect(
      within(expectation).getAllByRole("row", { name: /Unexpected/ }).length,
    ).toBeGreaterThan(0);
    expect(
      within(expectation).queryAllByText("There may be more rows."),
    ).toHaveLength(isNoteShown ? 1 : 0);
    expect(
      within(expectation).queryByText("Some rows are not shown."),
    ).not.toBeInTheDocument();
  });

  it.each([
    {
      description: "a zero-width space",
      actual: "a\u200bb",
      expected: "ab",
      actualText: '"a\\u200bb"',
      expectedText: "ab",
    },
    {
      description: "the form of an accented letter",
      actual: "cafe\u0301",
      expected: "caf\u00e9",
      actualText: '"cafe\\u0301"',
      expectedText: "caf\u00e9",
    },
    {
      description: "a no-break space in place of a space",
      actual: "a\u00a0b",
      expected: "a b",
      actualText: '"a\\u00a0b"',
      expectedText: "a b",
    },
  ])(
    "shows texts that differ only by $description differently",
    async ({ actual, expected, actualText, expectedText }) => {
      setup({
        run: createFailedRun({
          name: "order status",
          type: "equals",
          status: "failed",
          columns: [{ name: "status", database_type: "text" }],
          "row-counts": { actual: 1, expected: 1 },
          "extra-rows": [{ status: actual }],
          "missing-rows": [{ status: expected }],
          "cell-mismatches": [{ column: "status", expected, actual }],
          truncated: 0,
        }),
      });

      const unexpected = await screen.findByRole("row", { name: /Unexpected/ });
      expect(within(unexpected).getByText(actualText)).toBeInTheDocument();
      const missing = screen.getByRole("row", { name: /Missing/ });
      expect(within(missing).getByText(expectedText)).toBeInTheDocument();
    },
  );

  it.each([
    {
      description:
        "says that long text values are shortened when a value was cut for storage",
      status: `${"x".repeat(997)}...`,
      isNoteShown: true,
    },
    {
      description:
        "does not say that long text values are shortened when no value was cut",
      status: `${"x".repeat(990)}...`,
      isNoteShown: false,
    },
  ])("$description", async ({ status, isNoteShown }) => {
    setup({
      run: createFailedRun({
        name: "order status",
        type: "empty",
        status: "failed",
        columns: [{ name: "status", database_type: "text" }],
        sample: [{ status }],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "order status",
    });
    expect(
      within(expectation).getByRole("row", { name: /Unexpected/ }),
    ).toBeInTheDocument();
    expect(
      within(expectation).queryAllByText(
        "Long text values are shortened, so values shown as equal may differ.",
      ),
    ).toHaveLength(isNoteShown ? 1 : 0);
  });

  it("names the one column that differs in the singular", async () => {
    setup({
      run: createFailedRun({
        name: "revenue per customer",
        type: "equals",
        status: "failed",
        columns: [
          { name: "customer", database_type: "text" },
          { name: "revenue", database_type: "integer" },
        ],
        "row-counts": { actual: 1, expected: 1 },
        "extra-rows": [{ customer: "Ada", revenue: 120 }],
        "missing-rows": [{ customer: "Ada", revenue: 150 }],
        "cell-mismatches": [{ column: "revenue", expected: 150, actual: 120 }],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "revenue per customer",
    });
    expect(
      within(expectation).getByText("Column that differs: revenue"),
    ).toBeInTheDocument();
  });

  it("does not show the run of a test of another transform than the URL names", async () => {
    setupGetTransformEndpoint(
      createMockTransform({ id: 5, name: "Other", source: QUERY_SOURCE }),
    );
    setup({
      run: createMockDataTestRunDetail({ id: 7, test_id: 2 }),
      initialRoute: Urls.dataTestRun(Urls.transformTest(5, 2), 7),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();
  });

  it("says that some rows are not shown when an equals result with rows was truncated", async () => {
    setup({
      run: createFailedRun({
        name: "all orders",
        type: "equals",
        status: "failed",
        columns: [{ name: "id", database_type: "integer" }],
        "row-counts": { actual: 60, expected: 1 },
        "extra-rows": [{ id: 31 }],
        "missing-rows": [{ id: 32 }],
        "cell-mismatches": [],
        truncated: 9,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "all orders",
    });
    expect(
      within(expectation).getByText("Some rows are not shown."),
    ).toBeInTheDocument();
  });

  it("does not say that rows are not shown when a failed result was not truncated", async () => {
    setup({
      run: createFailedRun({
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: [{ refund_id: 31 }],
        truncated: 0,
      }),
    });

    const expectation = await screen.findByRole("group", {
      name: "no refunds",
    });
    const row = within(expectation).getByRole("row", { name: /Unexpected/ });
    expect(within(row).getByText("31")).toBeInTheDocument();
    expect(
      within(expectation).queryByText("Some rows are not shown."),
    ).not.toBeInTheDocument();
  });

  it("stops asking for the run once it has ended", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    let run = createMockDataTestRunDetail({
      id: 7,
      test_id: 2,
      status: "started",
    });
    setup({ run, runResponse: () => run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();
    expect(getRunRequests()).toHaveLength(1);

    await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL));
    await waitFor(() => expect(getRunRequests()).toHaveLength(2));

    run = { ...run, status: "failed" };
    await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL));
    expect(
      await screen.findByText("This run has no stored result."),
    ).toBeInTheDocument();
    expect(getRunRequests()).toHaveLength(3);

    await act(() => jest.advanceTimersByTimeAsync(3 * POLLING_INTERVAL));
    expect(getRunRequests()).toHaveLength(3);
  });

  it("says that a run in progress is in progress to a viewer who may not see its result", async () => {
    setup({
      run: createMockDataTestRunDetail({
        test_id: 2,
        status: "started",
        result: null,
        can_read_result: false,
      }),
    });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText("This run is still in progress."),
    ).toBeInTheDocument();
    expect(
      within(result).queryByText(
        "You don't have permission to see the result of this run.",
      ),
    ).not.toBeInTheDocument();
  });

  it("links to the transform", async () => {
    setup({ run: createMockDataTestRunDetail({ test_id: 2 }) });

    const page = await screen.findByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Transform" }),
    ).toHaveAttribute("href", Urls.transform(1));
  });
});

function createRunWithSecretResult(
  opts: Pick<DataTestRunDetail, "can_read_result">,
): DataTestRunDetail {
  return createMockDataTestRunDetail({
    ...createFailedRun({
      name: "secret expectation",
      type: "empty",
      status: "failed",
      columns: [{ name: "ssn", database_type: "text" }],
      sample: [{ ssn: "123-45-6789" }],
      truncated: 0,
    }),
    ...opts,
  });
}
