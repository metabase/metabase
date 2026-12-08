import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpointError,
  setupDatabasesEndpoints,
  setupForbiddenMeasureEndpoint,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupMeasureEndpoint,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
  setupSchemaEndpoints,
  setupTableEndpointError,
  setupTableEndpoints,
  setupTableQueryMetadataEndpointError,
  setupUpdateMeasureEndpoint,
} from "__support__/server-mocks";
import { PERMISSION_ERROR } from "__support__/server-mocks/constants";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { measureApi } from "metabase/api";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { MeasureTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
  createMockDatabase,
  createMockMeasure,
  createMockMeasureTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { MeasureTestOverviewPage } from "./MeasureTestOverviewPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const OTHER_TABLE_ID = 99;
const MEASURE_ID = 7;
const TEST_ID = 2;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  measureId: MEASURE_ID,
};

const MISSING_TEST_ID = 99;
const SLOW_TEST_ID = 98;
const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const SLOW_RESPONSE_DELAY = 500;
const FORBIDDEN_MEASURE_ID = 8;
const UNLISTED_DATABASE_ID = 99;

type SetupOpts = {
  test?: MeasureTest;
  canRunNativeQueries?: boolean;
  isMeasureArchived?: boolean;
  tableDatabaseId?: number;
  tableMetadataError?: string;
  tableError?: string;
  hasDatabaseListError?: boolean;
  location?: "published-table" | "data-model";
  initialRoute?: string;
  reloadError?: string;
  runError?: {
    status: number;
    body: { message: string; "error-code": string };
  };
};

function setup({
  test = createMockMeasureTest({
    id: TEST_ID,
    measure_id: MEASURE_ID,
    name: "Refunds are not counted",
  }),
  canRunNativeQueries = true,
  isMeasureArchived = false,
  tableDatabaseId = DATABASE_ID,
  tableMetadataError,
  tableError,
  hasDatabaseListError = false,
  location = "published-table",
  initialRoute,
  reloadError,
  runError,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({
    id: DATABASE_ID,
    name: "Warehouse",
    native_permissions: canRunNativeQueries ? "write" : "none",
  });
  if (hasDatabaseListError) {
    setupDatabaseListEndpointError({
      status: 500,
      body: { message: "Databases are unavailable" },
    });
  } else {
    setupDatabasesEndpoints([database]);
  }
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupSchemaEndpoints(database);
  if (tableMetadataError) {
    setupTableQueryMetadataEndpointError(TABLE_ID, tableMetadataError);
  }
  if (tableError) {
    setupTableEndpointError(TABLE_ID, tableError);
  }
  setupTableEndpoints(
    createMockTable({
      id: TABLE_ID,
      db_id: tableDatabaseId,
      db: database,
      schema: "PUBLIC",
      display_name: "Orders",
    }),
  );
  const measure = createMockMeasure({
    id: MEASURE_ID,
    name: "Total revenue",
    table_id: TABLE_ID,
    archived: isMeasureArchived,
  });
  setupMeasureEndpoint(measure);
  setupForbiddenMeasureEndpoint(FORBIDDEN_MEASURE_ID);
  setupUpdateMeasureEndpoint(measure);
  if (reloadError) {
    setupGetDataTestEndpoint("measure", test, { repeat: 1 });
    setupGetDataTestEndpointError("measure", test.id, {
      status: 500,
      body: reloadError,
    });
  } else {
    setupGetDataTestEndpoint("measure", test);
  }
  setupGetDataTestEndpointError("measure", MISSING_TEST_ID, {
    status: 404,
    body: "No such test",
  });
  setupGetDataTestEndpoint(
    "measure",
    createMockMeasureTest({ id: SLOW_TEST_ID, measure_id: MEASURE_ID }),
    { delay: SLOW_RESPONSE_DELAY },
  );
  if (runError) {
    setupRunDataTestEndpointError("measure", test.id, runError);
  } else {
    setupRunDataTestEndpoint("measure", test.id, {
      status: "passed",
      expectations: [],
      tables: {},
    });
  }

  return renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/measures/:measureId/tests/:testId"
        element={<MeasureTestOverviewPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests/:testId"
        element={<MeasureTestOverviewPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute:
        initialRoute ??
        (location === "data-model"
          ? Urls.dataTest(
              Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
              test.id,
            )
          : Urls.dataTest(
              Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
              test.id,
            )),
    },
  );
}

describe("MeasureTestOverviewPage", () => {
  it("shows the test name with breadcrumbs back to the measure tests and the table measures", async () => {
    setup();

    expect(await screen.findAllByText("Refunds are not counted")).toHaveLength(
      2,
    );
    expect(
      await screen.findByRole("link", { name: "Total revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioPublishedTableMeasureTestList(TABLE_ID, MEASURE_ID),
    );
    expect(screen.getByRole("link", { name: "Orders" })).toHaveAttribute(
      "href",
      Urls.dataStudioTableMeasures(TABLE_ID),
    );
  });

  it("shows data model breadcrumbs for a data model measure test", async () => {
    setup({ location: "data-model" });

    expect(
      await screen.findByRole("link", { name: "Total revenue" }),
    ).toHaveAttribute(
      "href",
      Urls.dataStudioDataModelMeasureTestList(DATA_MODEL_PARAMS),
    );
    expect(screen.getByRole("link", { name: "Warehouse" })).toHaveAttribute(
      "href",
      Urls.dataStudioData({ databaseId: DATABASE_ID }),
    );
    expect(screen.getByRole("link", { name: "Orders" })).toHaveAttribute(
      "href",
      Urls.dataStudioData({
        databaseId: DATABASE_ID,
        schemaName: "PUBLIC",
        tableId: TABLE_ID,
        tab: "measures",
      }),
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.dataTestRuns(
        Urls.dataTest(
          Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
          TEST_ID,
        ),
      ),
    );
  });

  it("says not found when the test belongs to another measure", async () => {
    setup({
      test: createMockMeasureTest({ id: TEST_ID, measure_id: MEASURE_ID + 1 }),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it("says not found when the URL names a table other than the measure's", async () => {
    setup({
      initialRoute: Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(OTHER_TABLE_ID, MEASURE_ID),
        TEST_ID,
      ),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it("says not found when the test id in the URL is not a number", async () => {
    setup({
      initialRoute: `${Urls.dataStudioPublishedTableMeasureTestList(TABLE_ID, MEASURE_ID)}/nope`,
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says not found when the database id in the URL is not a number", async () => {
    setup({
      initialRoute: `/data-studio/data/database/abc/schema/abc:PUBLIC/table/${TABLE_ID}/measures/${MEASURE_ID}/tests/${TEST_ID}`,
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called(`path:/api/ee/measure-test/${TEST_ID}`),
    ).toBe(false);
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({
      initialRoute: Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
        MISSING_TEST_ID,
      ),
    });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it("shows the error when the measure can't be loaded", async () => {
    setup({
      initialRoute: Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(TABLE_ID, FORBIDDEN_MEASURE_ID),
        TEST_ID,
      ),
    });

    expect(await screen.findByText(PERMISSION_ERROR)).toBeInTheDocument();
  });

  it("shows the error when the measure's table can't be loaded", async () => {
    setup({ tableMetadataError: "The table could not be loaded" });

    expect(
      await screen.findByText("The table could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({
      initialRoute: Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
        SLOW_TEST_ID,
      ),
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId("measure-test-overview"),
    ).not.toBeInTheDocument();
  });

  it("selects the Overview tab", async () => {
    setup();

    expect(
      await screen.findByRole("tab", { name: "Overview" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("shows the error when the test can't be reloaded after its measure is updated", async () => {
    const { store } = setup({ reloadError: "The test could not be reloaded" });
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await store.dispatch(
        measureApi.endpoints.updateMeasure.initiate({
          id: MEASURE_ID,
          name: "Paid",
          revision_message: "Rename",
        }),
      );
    });

    expect(
      await screen.findByText("The test could not be reloaded"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
  });

  it("reloads the test when its measure is updated", async () => {
    const { store } = setup();
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await store.dispatch(
        measureApi.endpoints.updateMeasure.initiate({
          id: MEASURE_ID,
          name: "Paid",
          revision_message: "Rename",
        }),
      );
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/measure-test/${TEST_ID}`, {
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
      test: createMockMeasureTest({
        id: TEST_ID,
        measure_id: MEASURE_ID,
        last_run: createMockDataTestRun({
          test_type: "measure",
          status: "failed",
        }),
      }),
    });

    const runsUrl = Urls.dataTestRuns(
      Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
        TEST_ID,
      ),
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
      event_detail: "measure",
      target_id: TEST_ID,
      triggered_from: "test_overview",
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(
          `path:/api/ee/measure-test/${TEST_ID}/run`,
          { method: "POST" },
        ),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/measure-test/${TEST_ID}`),
      ).toHaveLength(2);
    });
  });

  it("reloads the test after a run that ends in an error", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message: "A test input could not be created.",
          "error-code": "measure-test.setup-failed",
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/measure-test/${TEST_ID}`, {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("disables running for users who can't run native queries on the database", async () => {
    setup({ canRunNativeQueries: false });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("disables running when the measure's database is not in the database list", async () => {
    setup({ tableDatabaseId: UNLISTED_DATABASE_ID });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("shows the error when the databases can't be loaded", async () => {
    setup({ hasDatabaseListError: true });

    expect(
      await screen.findByText("Databases are unavailable"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
  });

  it("shows the error when the table of the measure can't be read for the run rule", async () => {
    setup({ tableError: "The table is unavailable" });

    expect(
      await screen.findByText("The table is unavailable"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
  });

  it("enables running for a measure that is not archived", async () => {
    setup();

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeEnabled();
  });

  it("disables running for an archived measure", async () => {
    setup({ isMeasureArchived: true });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it("shows the rows that stand in for the input tables", async () => {
    setup({
      test: createMockMeasureTest({
        id: TEST_ID,
        measure_id: MEASURE_ID,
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
        "The measure reads this test data instead of the real tables.",
      ),
    ).toBeInTheDocument();
    const orders = within(inputs).getByLabelText("public.orders");
    expect(within(orders).getByText("2 rows")).toBeInTheDocument();
    expect(within(orders).getByText("refunded")).toBeInTheDocument();
  });

  it("shows the checks on the value the measure computes", async () => {
    setup({
      test: createMockMeasureTest({
        id: TEST_ID,
        measure_id: MEASURE_ID,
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
      within(output).getByText("Checks on the value the measure computes."),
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
