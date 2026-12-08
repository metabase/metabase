import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
  setupMeasureEndpoint,
  setupSchemaEndpoints,
  setupTableEndpoints,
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
  createMockCollection,
  createMockDataTestRunDetail,
  createMockDatabase,
  createMockMeasure,
  createMockMeasureTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { MeasureTestRunPage } from "./MeasureTestRunPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const MEASURE_ID = 7;
const TEST_ID = 2;
const RUN_ID = 9;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  measureId: MEASURE_ID,
};

const RUN = createMockDataTestRunDetail({
  id: RUN_ID,
  test_type: "measure",
  test_id: TEST_ID,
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

type SetupOpts = {
  location?: "published-table" | "data-model";
  run?: DataTestRunDetail;
  runResponse?: MockResponse<DataTestRunDetail>;
  runError?: { status: number; body: string };
};

function setup({
  location = "published-table",
  run = RUN,
  runResponse = run,
  runError,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({
    id: DATABASE_ID,
    native_permissions: "write",
  });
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
    }),
  );
  if (runError !== undefined) {
    setupGetDataTestRunEndpointWithError(run.id, runError);
  } else {
    setupGetDataTestRunEndpoint(run, runResponse);
  }

  renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/measures/:measureId/tests/:testId/runs/:runId"
        element={<MeasureTestRunPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests/:testId/runs/:runId"
        element={<MeasureTestRunPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute: Urls.dataTestRun(
        location === "data-model"
          ? Urls.dataTest(
              Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
              TEST_ID,
            )
          : Urls.dataTest(
              Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
              TEST_ID,
            ),
        run.id,
      ),
    },
  );
}

describe("MeasureTestRunPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("shows the stored result of a run of the measure test", async () => {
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

  it("links back to the runs and the measure of a published table", async () => {
    setup();

    const breadcrumbs = within(
      await screen.findByTestId("measure-test-header"),
    ).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRuns(
        Urls.dataTest(
          Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
          TEST_ID,
        ),
      ),
    );
    const page = screen.getByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Total revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
    );
  });

  it("links back to the runs and the measure of a data model table", async () => {
    setup({ location: "data-model" });

    const breadcrumbs = within(
      await screen.findByTestId("measure-test-header"),
    ).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRuns(
        Urls.dataTest(
          Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
          TEST_ID,
        ),
      ),
    );
    const page = screen.getByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Total revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
    );
  });

  it("shows the run in the title and links the breadcrumbs to the test and its runs", async () => {
    setup();

    const header = await screen.findByTestId("measure-test-header");
    const breadcrumbs = within(header).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Refunds" }),
    ).toHaveAttribute(
      "href",
      Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
        TEST_ID,
      ),
    );
    expect(
      within(breadcrumbs).getByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRuns(
        Urls.dataTest(
          Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
          TEST_ID,
        ),
      ),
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
      within(screen.getByTestId("measure-test-header")).getAllByText(
        /Run from/,
      ),
    ).toHaveLength(2);
    expect(screen.queryAllByRole("tab")).toHaveLength(0);
  });

  it.each([
    {
      description: "another test",
      test_type: "measure" as const,
      test_id: TEST_ID + 1,
    },
    {
      description: "a test of another type",
      test_type: "card" as const,
      test_id: TEST_ID,
    },
  ])(
    "shows no title or breadcrumb of a run of $description",
    async ({ test_type, test_id }) => {
      setup({
        run: createMockDataTestRunDetail({
          id: RUN_ID + 1,
          test_type,
          test_id,
        }),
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
