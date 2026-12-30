import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetTransformEndpoint,
  setupGetTransformTestEndpoint,
  setupRunTransformTestEndpoint,
} from "__support__/server-mocks";
import {
  act,
  getScrollIntoViewMock,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { QueryTransformSource, TransformTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
  createMockDataTestSqlData,
  createMockDatabase,
  createMockTransform,
  createMockTransformTest,
} from "metabase-types/api/mocks";

import { TransformTestOverviewPage } from "./TransformTestOverviewPage";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const QUERY_SOURCE: QueryTransformSource = {
  type: "query",
  query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
};

const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  test?: TransformTest;
  hash?: string;
};

function setup({
  test = createMockTransformTest({
    id: 2,
    transform_id: 1,
    name: "Refunded orders are excluded",
  }),
  hash = "",
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const transform = createMockTransform({
    id: 1,
    name: "Customer revenue",
    source: QUERY_SOURCE,
    target: {
      type: "table",
      schema: "analytics",
      name: "customer_revenue",
      database: 1,
    },
  });
  setupDatabasesEndpoints([createMockDatabase({ id: 1 })]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupGetTransformEndpoint(transform);
  setupGetTransformTestEndpoint(test);
  setupGetDataTestEndpoint(
    "transform",
    createMockTransformTest({ id: SLOW_TEST_ID, transform_id: 1 }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunTransformTestEndpoint(test.id, {
    status: "passed",
    expectations: [],
    tables: {},
  });

  return renderWithProviders(
    <Route
      path="/data-studio/transforms/:transformId/tests/:testId"
      element={<TransformTestOverviewPage />}
    />,
    {
      withRouter: true,
      initialRoute: `${Urls.transformTest({ id: transform.id }, test.id)}${hash}`,
    },
  );
}

describe("TransformTestOverviewPage", () => {
  afterEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("shows the test name with a breadcrumb back to the transform tests", async () => {
    setup();

    expect(
      await screen.findAllByText("Refunded orders are excluded"),
    ).toHaveLength(2);
    expect(
      await screen.findByRole("link", { name: "Customer revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.transformTestList({ id: 1, name: "Customer revenue" }),
    );
  });

  it("shows a loading indicator, not the previous test, while another test of the transform loads", async () => {
    const { router } = setup();
    expect(
      await screen.findAllByText("Refunded orders are excluded"),
    ).not.toHaveLength(0);

    act(() => {
      router?.navigate(Urls.transformTest({ id: 1 }, SLOW_TEST_ID));
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId("transform-test-overview"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("Refunded orders are excluded"),
    ).not.toBeInTheDocument();
  });

  it("says when the test has never run", async () => {
    setup();

    expect(
      await screen.findByText("This test hasn't been run before."),
    ).toBeInTheDocument();
  });

  it("shows a passed last run as successful", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        last_run: createMockDataTestRun({ status: "passed" }),
      }),
    });

    expect(
      await screen.findByText(/Last ran .* successfully/),
    ).toBeInTheDocument();
  });

  it("links to all runs of the test", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        last_run: createMockDataTestRun({ status: "passed" }),
      }),
    });

    expect(
      await screen.findByRole("link", { name: "See all runs" }),
    ).toHaveAttribute("href", Urls.transformTestRuns({ id: 1 }, 2));
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.transformTestRuns({ id: 1, name: "Customer revenue" }, 2),
    );
  });

  it("shows a failed last run as failed", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        last_run: createMockDataTestRun({ status: "failed" }),
      }),
    });

    expect(await screen.findByText(/Last run failed/)).toBeInTheDocument();
  });

  it("runs the test from the Run this test section and reloads it", async () => {
    setup();

    expect(
      await screen.findByRole("heading", { name: "Run this test" }),
    ).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "transform_test_trigger_manual_run",
      target_id: 2,
      triggered_from: "test_overview",
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/ee/transform-test/2/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/transform-test/2"),
      ).toHaveLength(2);
    });
  });

  it("disables running for users who can't run the test", async () => {
    setup({
      test: createMockTransformTest({ id: 2, transform_id: 1, can_run: false }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("disables running when the database refuses every run, and says why", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        can_run: false,
        database_refusal: {
          message:
            "Data tests are not available on databases that use database routing.",
          error_code: "transform-test.routing-database",
          database_id: 1,
        },
      }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      "Data tests are not available on databases that use database routing.",
    );
  });

  it("shows the time the transform reads as the current time", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        now: "2026-10-13T00:00:00Z",
      }),
    });

    const region = await screen.findByRole("region", { name: "Current time" });
    expect(
      within(region).getByText("Oct 13, 2026 12:00 AM"),
    ).toBeInTheDocument();
  });

  it("shows no current time when the test uses the real one", async () => {
    setup();

    expect(
      await screen.findByRole("region", { name: "Inputs" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Current time" }),
    ).not.toBeInTheDocument();
  });

  it("shows the rows and queries that stand in for the input tables", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        inputs: [
          {
            table: { schema: "raw", name: "customers" },
            ...createMockDataTestRowsData({
              columns: [
                { name: "id", cast_type: "int" },
                { name: "country", cast_type: "text" },
              ],
              rows: [
                { id: 1, country: "US" },
                { id: 2, country: null },
              ],
            }),
          },
          {
            table: { schema: "raw", name: "orders" },
            ...createMockDataTestSqlData({
              sql: "SELECT 10 AS id, 'paid' AS status",
            }),
          },
        ],
      }),
    });

    const inputs = await screen.findByRole("region", { name: "Inputs" });
    const customers = within(inputs).getByLabelText("raw.customers");
    expect(within(customers).getByText("2 rows")).toBeInTheDocument();
    expect(within(customers).getByText("country")).toBeInTheDocument();
    expect(within(customers).getByText("US")).toBeInTheDocument();
    expect(within(customers).getByText("null")).toBeInTheDocument();

    const orders = within(inputs).getByLabelText("raw.orders");
    expect(
      within(orders).getByText("Rows returned by a query"),
    ).toBeInTheDocument();
    expect(
      await within(orders).findByText(/SELECT 10 AS id/),
    ).toBeInTheDocument();
  });

  it("shows the checks on the transform output", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        expectations: [
          createMockDataTestEqualsExpectation({
            name: "revenue per customer",
            columns: [{ name: "revenue", cast_type: "numeric" }],
            rows: [{ revenue: 120 }],
          }),
          createMockDataTestEmptyExpectation({
            name: "no negative revenue",
            sql: "SELECT * FROM analytics.customer_revenue WHERE revenue < 0",
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    expect(
      within(output).getByText(
        "Checks on analytics.customer_revenue, the table this transform writes.",
      ),
    ).toBeInTheDocument();

    const equals = within(output).getByLabelText("revenue per customer");
    expect(equals).toHaveAttribute(
      "id",
      "expectation-revenue%20per%20customer",
    );
    expect(
      within(equals).getByText("Must hold exactly these rows"),
    ).toBeInTheDocument();
    expect(within(equals).getByText("120")).toBeInTheDocument();

    const empty = within(output).getByLabelText("no negative revenue");
    expect(
      within(empty).getByText("This query must return no rows"),
    ).toBeInTheDocument();
    expect(
      await within(empty).findByText(/WHERE revenue < 0/),
    ).toBeInTheDocument();
  });

  it("shows an empty text and the text null differently from NULL in the rows of a check", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        expectations: [
          createMockDataTestEqualsExpectation({
            name: "order status",
            columns: [{ name: "status", cast_type: "text" }],
            rows: [{ status: "" }, { status: "null" }, { status: null }],
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    const rows = within(
      within(output).getByLabelText("order status"),
    ).getAllByRole("row");
    const cellTexts = rows.map((row) => row.textContent);
    expect(cellTexts).toEqual(expect.arrayContaining(['""', '"null"', "null"]));
  });

  it("shows a check whose name holds an unpaired surrogate", async () => {
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        expectations: [
          createMockDataTestEmptyExpectation({
            name: "broken \uD800 name",
            sql: "SELECT 1",
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    expect(within(output).getByLabelText("broken \uD800 name")).toHaveAttribute(
      "id",
      "expectation-broken%20%EF%BF%BD%20name",
    );
  });

  it("scrolls to the check that the URL fragment names", async () => {
    const scrollIntoView = jest.mocked(getScrollIntoViewMock());
    scrollIntoView.mockClear();
    setup({
      test: createMockTransformTest({
        id: 2,
        transform_id: 1,
        expectations: [
          createMockDataTestEmptyExpectation({
            name: "no negative revenue",
            sql: "SELECT 1",
          }),
          createMockDataTestEmptyExpectation({
            name: "no refunds",
            sql: "SELECT 2",
          }),
        ],
      }),
      hash: "#expectation-no%20refunds",
    });

    const output = await screen.findByRole("region", { name: "Output" });
    const named = within(output).getByLabelText("no refunds");
    const other = within(output).getByLabelText("no negative revenue");
    expect(scrollIntoView.mock.contexts).toContain(named);
    expect(scrollIntoView.mock.contexts).not.toContain(other);
  });
});
