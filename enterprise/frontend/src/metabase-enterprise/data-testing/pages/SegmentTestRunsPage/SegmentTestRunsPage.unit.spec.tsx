import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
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
const RUN_ID = 5;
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
          id: RUN_ID,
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
      ? Urls.dataTestRuns(
          Urls.dataTest(
            Urls.dataStudioDataModelSegment(DATA_MODEL_PARAMS),
            testId,
          ),
        )
      : Urls.dataTestRuns(
          Urls.dataTest(
            Urls.dataStudioPublishedTableSegment(TABLE_ID, SEGMENT_ID),
            testId,
          ),
        );

  const { router } = renderWithProviders(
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
  return { router };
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

  it("opens the page of a run of a published table segment test", async () => {
    const { router } = setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/library/tables/42/segments/7/tests/2/runs/5",
      ),
    );
  });

  it("opens the page of a run of a data model segment test", async () => {
    const { router } = setup({ location: "data-model" });
    const runUrl =
      "/data-studio/data/database/1/schema/1:PUBLIC/table/42/segments/7/tests/2/runs/5";

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute("href", runUrl);
    await userEvent.click(screen.getByRole("row", { name: /Ada Admin/ }));

    await waitFor(() => expect(router?.location.pathname).toBe(runUrl));
  });

  it("links a run to the URL of its page", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute(
      "href",
      "/data-studio/library/tables/42/segments/7/tests/2/runs/5",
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
