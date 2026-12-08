import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupListDataTestRunsEndpoint,
  setupMeasureEndpoint,
  setupRunDataTestEndpoint,
  setupSchemaEndpoints,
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
  createMockMeasure,
  createMockMeasureTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { MeasureTestRunsPage } from "./MeasureTestRunsPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const MEASURE_ID = 7;
const TEST_ID = 2;
const RUN_ID = 5;
const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const SLOW_RESPONSE_DELAY = 500;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  measureId: MEASURE_ID,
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
  setupMeasureEndpoint(
    createMockMeasure({
      id: MEASURE_ID,
      name: "Total revenue",
      table_id: TABLE_ID,
    }),
  );
  setupGetDataTestEndpoint(
    "measure",
    createMockMeasureTest({
      id: TEST_ID,
      measure_id: MEASURE_ID,
      name: "Refunds",
      can_run: canRun,
    }),
  );
  setupGetDataTestEndpointError("measure", MISSING_TEST_ID, {
    status: 404,
    body: "No such test",
  });
  setupGetDataTestEndpoint(
    "measure",
    createMockMeasureTest({ id: SLOW_TEST_ID, measure_id: MEASURE_ID }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  setupRunDataTestEndpoint("measure", TEST_ID, {
    status: "passed",
    expectations: [],
    tables: {},
  });
  setupListDataTestRunsEndpoint(
    createMockListDataTestRunsResponse({
      data: [
        createMockDataTestRunWithUser({
          id: RUN_ID,
          test_type: "measure",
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
            Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
            testId,
          ),
        )
      : Urls.dataTestRuns(
          Urls.dataTest(
            Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
            testId,
          ),
        );

  const { router } = renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/measures/:measureId/tests/:testId/runs"
        element={<MeasureTestRunsPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests/:testId/runs"
        element={<MeasureTestRunsPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute: trailingSlash ? `${runsUrl}/` : runsUrl,
    },
  );
  return { router };
}

describe("MeasureTestRunsPage", () => {
  it("lists the runs of the measure test", async () => {
    setup();

    const row = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(row).getByText("Failed")).toBeInTheDocument();

    expect(
      fetchMock.callHistory.called("path:/api/ee/data-test-run", {
        method: "GET",
        query: { "test-type": "measure", "test-id": String(TEST_ID) },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ testId: SLOW_TEST_ID });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("measure-test-runs")).not.toBeInTheDocument();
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

  it("opens the page of a run of a published table measure test", async () => {
    const { router } = setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/library/tables/42/measures/7/tests/2/runs/5",
      ),
    );
  });

  it("opens the page of a run of a data model measure test", async () => {
    const { router } = setup({ location: "data-model" });
    const runUrl =
      "/data-studio/data/database/1/schema/1:PUBLIC/table/42/measures/7/tests/2/runs/5";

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
      "/data-studio/library/tables/42/measures/7/tests/2/runs/5",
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
