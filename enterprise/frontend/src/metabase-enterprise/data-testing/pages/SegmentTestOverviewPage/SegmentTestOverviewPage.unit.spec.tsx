import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupGetSegmentTestEndpoint,
  setupGetSegmentTestEndpointError,
  setupRunSegmentTestEndpoint,
  setupRunSegmentTestEndpointError,
  setupSchemaEndpoints,
  setupSegmentStoreEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { segmentApi } from "metabase/api";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { SegmentTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
  createMockDatabase,
  createMockSegment,
  createMockSegmentTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { SegmentTestOverviewPage } from "./SegmentTestOverviewPage";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const DATABASE_ID = 1;
const TABLE_ID = 42;
const OTHER_TABLE_ID = 99;
const SEGMENT_ID = 7;
const TEST_ID = 2;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  segmentId: SEGMENT_ID,
};

const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  test?: SegmentTest;
  location?: "published-table" | "data-model";
  urlTableId?: number;
  initialRoute?: string;
  runError?: {
    status: number;
    body: { message: string; "error-code": string };
  };
};

function setup({
  test = createMockSegmentTest({
    id: TEST_ID,
    segment_id: SEGMENT_ID,
    name: "Refunds are excluded",
  }),
  location = "published-table",
  urlTableId = TABLE_ID,
  initialRoute,
  runError,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({
    id: DATABASE_ID,
    name: "Warehouse",
  });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupSchemaEndpoints(database);
  setupTableEndpoints(
    createMockTable({
      id: TABLE_ID,
      db_id: DATABASE_ID,
      db: database,
      schema: "PUBLIC",
      display_name: "Orders",
    }),
  );
  setupTableEndpoints(
    createMockTable({
      id: OTHER_TABLE_ID,
      db_id: DATABASE_ID,
      db: database,
      schema: "PUBLIC",
      display_name: "People",
    }),
  );
  setupSegmentStoreEndpoints([
    createMockSegment({
      id: SEGMENT_ID,
      name: "Paid orders",
      table_id: TABLE_ID,
    }),
  ]);
  setupGetSegmentTestEndpoint(test);
  setupGetSegmentTestEndpointError(MISSING_TEST_ID, {
    status: 404,
    message: "No such test",
  });
  setupGetSegmentTestEndpoint(
    createMockSegmentTest({ id: SLOW_TEST_ID, segment_id: SEGMENT_ID }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  if (runError) {
    setupRunSegmentTestEndpointError(test.id, runError);
  } else {
    setupRunSegmentTestEndpoint(test.id, {
      status: "passed",
      expectations: [],
      tables: {},
    });
  }

  return renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/segments/:segmentId/tests/:testId"
        element={<SegmentTestOverviewPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests/:testId"
        element={<SegmentTestOverviewPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute:
        initialRoute ??
        (location === "data-model"
          ? Urls.dataStudioDataModelSegmentTest(DATA_MODEL_PARAMS, test.id)
          : Urls.dataStudioPublishedTableSegmentTest(
              urlTableId,
              SEGMENT_ID,
              test.id,
            )),
    },
  );
}

describe("SegmentTestOverviewPage", () => {
  it("shows the test name with breadcrumbs back to the segment tests and the table segments", async () => {
    setup();

    expect(await screen.findAllByText("Refunds are excluded")).toHaveLength(2);
    expect(
      await screen.findByRole("link", { name: "Paid orders" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioPublishedTableSegmentTestList(TABLE_ID, SEGMENT_ID),
    );
    expect(screen.getByRole("link", { name: "Orders" })).toHaveAttribute(
      "href",
      Urls.dataStudioTableSegments(TABLE_ID),
    );
  });

  it("shows data model breadcrumbs for a data model segment test", async () => {
    setup({ location: "data-model" });

    expect(
      await screen.findByRole("link", { name: "Paid orders" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioDataModelSegmentTestList(DATA_MODEL_PARAMS),
    );
    expect(screen.getByRole("link", { name: "Warehouse" })).toHaveAttribute(
      "href",
      Urls.dataStudioData({ databaseId: DATABASE_ID }),
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.dataStudioDataModelSegmentTestRuns(DATA_MODEL_PARAMS, TEST_ID),
    );
  });

  it("says not found when the test belongs to another segment", async () => {
    setup({
      test: createMockSegmentTest({ id: TEST_ID, segment_id: SEGMENT_ID + 1 }),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it("says not found when the database id of the URL is malformed", async () => {
    setup({
      initialRoute: Urls.dataStudioDataModelSegmentTest(
        DATA_MODEL_PARAMS,
        TEST_ID,
      ).replace(`/database/${DATABASE_ID}/`, "/database/not-a-number/"),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it("says not found when the URL names another table than the segment's", async () => {
    setup({ urlTableId: OTHER_TABLE_ID });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it("says not found when the test id in the URL is not a number", async () => {
    setup({
      initialRoute: `${Urls.dataStudioPublishedTableSegmentTestList(TABLE_ID, SEGMENT_ID)}/nope`,
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({
      initialRoute: Urls.dataStudioPublishedTableSegmentTest(
        TABLE_ID,
        SEGMENT_ID,
        MISSING_TEST_ID,
      ),
    });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({
      initialRoute: Urls.dataStudioPublishedTableSegmentTest(
        TABLE_ID,
        SEGMENT_ID,
        SLOW_TEST_ID,
      ),
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId("segment-test-overview"),
    ).not.toBeInTheDocument();
  });

  it("shows a loading indicator, not the previous test, while another test of the segment loads", async () => {
    const { router } = setup();
    expect(await screen.findAllByText("Refunds are excluded")).not.toHaveLength(
      0,
    );

    act(() => {
      router?.navigate(
        Urls.dataStudioPublishedTableSegmentTest(
          TABLE_ID,
          SEGMENT_ID,
          SLOW_TEST_ID,
        ),
      );
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId("segment-test-overview"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("Refunds are excluded")).not.toBeInTheDocument();
  });

  it("reloads the test when its segment is updated", async () => {
    const { store } = setup();
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await store.dispatch(
        segmentApi.endpoints.updateSegment.initiate({
          id: SEGMENT_ID,
          name: "Paid",
          revision_message: "Rename",
        }),
      );
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/segment-test/${TEST_ID}`, {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("says when the test has never run", async () => {
    setup();

    expect(
      await screen.findByText("This test hasn't been run before."),
    ).toBeInTheDocument();
  });

  it("shows a failed last run as failed and links to all runs", async () => {
    setup({
      test: createMockSegmentTest({
        id: TEST_ID,
        segment_id: SEGMENT_ID,
        last_run: createMockDataTestRun({
          test_type: "segment",
          status: "failed",
        }),
      }),
    });

    const runsUrl = Urls.dataStudioPublishedTableSegmentTestRuns(
      TABLE_ID,
      SEGMENT_ID,
      TEST_ID,
    );
    expect(await screen.findByText(/Last run failed/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "See all runs" })).toHaveAttribute(
      "href",
      runsUrl,
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      runsUrl,
    );
  });

  it("runs the test and reloads it", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_trigger_manual_run",
      event_detail: "segment",
      target_id: TEST_ID,
      triggered_from: "test_overview",
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(
          `path:/api/ee/segment-test/${TEST_ID}/run`,
          { method: "POST" },
        ),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/segment-test/${TEST_ID}`),
      ).toHaveLength(2);
    });
  });

  it("reloads the test after a run that ends in an error", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message: "A test input could not be created.",
          "error-code": "segment-test.setup-failed",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/segment-test/${TEST_ID}`, {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("disables running for users who can't run the test", async () => {
    setup({
      test: createMockSegmentTest({
        id: TEST_ID,
        segment_id: SEGMENT_ID,
        can_run: false,
      }),
    });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("shows the rows that stand in for the input tables", async () => {
    setup({
      test: createMockSegmentTest({
        id: TEST_ID,
        segment_id: SEGMENT_ID,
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
        "The segment reads this test data instead of the real tables.",
      ),
    ).toBeInTheDocument();
    const orders = within(inputs).getByLabelText("public.orders");
    expect(within(orders).getByText("2 rows")).toBeInTheDocument();
    expect(within(orders).getByText("refunded")).toBeInTheDocument();
  });

  it("shows the checks on the rows the segment matches", async () => {
    setup({
      test: createMockSegmentTest({
        id: TEST_ID,
        segment_id: SEGMENT_ID,
        expectations: [
          createMockDataTestEqualsExpectation({
            name: "only paid orders match",
            columns: [{ name: "total", cast_type: "numeric" }],
            rows: [{ total: 10 }],
          }),
          createMockDataTestEmptyExpectation({
            name: "no refunded orders",
            sql: "SELECT * FROM {{output}} WHERE status = 'refunded'",
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    expect(
      within(output).getByText("Checks on the rows the segment matches."),
    ).toBeInTheDocument();

    const equals = within(output).getByLabelText("only paid orders match");
    expect(
      within(equals).getByText("Must hold exactly these rows"),
    ).toBeInTheDocument();
    expect(within(equals).getByText("10")).toBeInTheDocument();

    const empty = within(output).getByLabelText("no refunded orders");
    expect(
      await within(empty).findByText(/WHERE status = 'refunded'/),
    ).toBeInTheDocument();
  });
});
