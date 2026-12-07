import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetSegmentTestEndpoint,
  setupGetSegmentTestEndpointError,
  setupListDataTestRunsEndpoint,
  setupRunSegmentTestEndpoint,
  setupSchemaEndpoints,
  setupSegmentEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockCollection,
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockDatabase,
  createMockListDataTestRunsResponse,
  createMockSegment,
  createMockSegmentTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { SegmentTestRunsPage } from "./SegmentTestRunsPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const SEGMENT_ID = 7;
const TEST_ID = 2;
const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  segmentId: SEGMENT_ID,
};

type SetupOpts = {
  location?: "published-table" | "data-model";
  trailingSlash?: boolean;
  testId?: number;
  canRun?: boolean;
};

function setup({
  location = "published-table",
  trailingSlash = false,
  testId = TEST_ID,
  canRun = true,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({ id: DATABASE_ID });
  setupDatabasesEndpoints([database]);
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
  setupSegmentEndpoint(
    createMockSegment({
      id: SEGMENT_ID,
      name: "Paid orders",
      table_id: TABLE_ID,
    }),
  );
  setupGetSegmentTestEndpoint(
    createMockSegmentTest({
      id: TEST_ID,
      segment_id: SEGMENT_ID,
      name: "Refunds",
      can_run: canRun,
    }),
  );
  setupGetSegmentTestEndpointError(MISSING_TEST_ID, {
    status: 404,
    message: "No such test",
  });
  setupGetSegmentTestEndpoint(
    createMockSegmentTest({ id: SLOW_TEST_ID, segment_id: SEGMENT_ID }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunSegmentTestEndpoint(TEST_ID, {
    status: "passed",
    expectations: [],
    tables: {},
  });
  setupListDataTestRunsEndpoint(
    createMockListDataTestRunsResponse({
      data: [
        createMockDataTestRunWithUser({
          id: 1,
          test_type: "segment",
          test_id: TEST_ID,
          status: "failed",
          initiated_by_user: createMockDataTestRunUser({
            common_name: "Ada Admin",
          }),
        }),
      ],
      total: 1,
    }),
  );

  const runsUrl =
    location === "data-model"
      ? Urls.dataStudioDataModelSegmentTestRuns(DATA_MODEL_PARAMS, testId)
      : Urls.dataStudioPublishedTableSegmentTestRuns(
          TABLE_ID,
          SEGMENT_ID,
          testId,
        );

  renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/segments/:segmentId/tests/:testId/runs"
        element={<SegmentTestRunsPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests/:testId/runs"
        element={<SegmentTestRunsPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute: trailingSlash ? `${runsUrl}/` : runsUrl,
    },
  );
}

describe("SegmentTestRunsPage", () => {
  it("lists the runs of the segment test", async () => {
    setup();

    const row = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(row).getByText("Failed")).toBeInTheDocument();

    expect(
      fetchMock.callHistory.called("path:/api/ee/data-test-run", {
        method: "GET",
        query: { "test-type": "segment", "test-id": String(TEST_ID) },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ testId: SLOW_TEST_ID });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("segment-test-runs")).not.toBeInTheDocument();
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({ testId: MISSING_TEST_ID });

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

  it("links the selected run back to the published table segment", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    const sidebar = await screen.findByTestId("data-test-run-sidebar");
    expect(
      await within(sidebar).findByRole("link", { name: "Paid orders" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioPublishedTableSegment(TABLE_ID, SEGMENT_ID),
    );
  });

  it("links the selected run back to the data model segment", async () => {
    setup({ location: "data-model" });

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    const sidebar = await screen.findByTestId("data-test-run-sidebar");
    expect(
      await within(sidebar).findByRole("link", { name: "Paid orders" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioDataModelSegment(DATA_MODEL_PARAMS),
    );
  });

  it("selects the Runs tab on a runs URL that ends in a slash", async () => {
    setup({ trailingSlash: true });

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
