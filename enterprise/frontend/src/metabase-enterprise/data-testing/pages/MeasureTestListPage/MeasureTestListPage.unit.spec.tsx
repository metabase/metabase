import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupListDataTestsEndpoint,
  setupListDataTestsEndpointError,
  setupMeasureEndpoint,
  setupRunDataTestEndpoint,
  setupSchemaEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Measure, MeasureTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRun,
  createMockDatabase,
  createMockMeasure,
  createMockMeasureTest,
  createMockTable,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  DataModelMeasureTestListPage,
  PublishedTableMeasureTestListPage,
} from "./MeasureTestListPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const MEASURE_ID = 7;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  measureId: MEASURE_ID,
};
const PUBLISHED_TABLE_TEST_LIST_PATH = `/data-studio/library/tables/${TABLE_ID}/measures/${MEASURE_ID}/tests`;
const DATA_MODEL_TEST_LIST_PATH = `/data-studio/data/database/${DATABASE_ID}/schema/${DATABASE_ID}:PUBLIC/table/${TABLE_ID}/measures/${MEASURE_ID}/tests`;
const COUNT_DEFINITION = Lib.createTestJsQuery(SAMPLE_PROVIDER, {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: [{ type: "operator", operator: "count" }],
    },
  ],
});
const TWO_AGGREGATIONS_DEFINITION = Lib.createTestJsQuery(SAMPLE_PROVIDER, {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: [
        { type: "operator", operator: "count" },
        { type: "operator", operator: "count" },
      ],
    },
  ],
});

const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  tests?: MeasureTest[];
  location?: "published-table" | "data-model";
  definition?: Measure["definition"];
  listRequest?: "succeeds" | "fails" | "slow";
  initialRoute?: string;
};

function setup({
  tests = [],
  location = "published-table",
  definition,
  listRequest = "succeeds",
  initialRoute,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({ id: DATABASE_ID });
  const table = createMockTable({
    id: TABLE_ID,
    db_id: DATABASE_ID,
    db: database,
    schema: "PUBLIC",
    display_name: "Orders",
  });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupSchemaEndpoints(database);
  setupDatabasesEndpoints([database]);
  setupTableEndpoints(table);
  setupMeasureEndpoint(
    createMockMeasure({
      id: MEASURE_ID,
      name: "Total revenue",
      table_id: TABLE_ID,
      ...(definition ? { definition } : {}),
    }),
  );
  if (listRequest === "fails") {
    setupListDataTestsEndpointError("measure", "The tests could not be loaded");
  } else if (listRequest === "slow") {
    setupListDataTestsEndpoint("measure", tests, {
      delay: SLOW_RESPONSE_DELAY,
    });
  } else {
    setupListDataTestsEndpoint("measure", tests);
  }

  const storeInitialState = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transforms-testing": true,
      }),
    }),
  });
  setupEnterpriseOnlyPlugin("data-testing");

  const { router } = renderWithProviders(
    <>
      <Route
        path="/data-studio/library/tables/:tableId/measures/:measureId/tests"
        element={<PublishedTableMeasureTestListPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests"
        element={<DataModelMeasureTestListPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute:
        initialRoute ??
        (location === "data-model"
          ? Urls.dataTestList(
              Urls.dataStudioDataModelMeasure(DATA_MODEL_PARAMS),
            )
          : Urls.dataTestList(
              Urls.dataStudioPublishedTableMeasure(TABLE_ID, MEASURE_ID),
            )),
      storeInitialState,
    },
  );
  return { router };
}

describe("MeasureTestListPage", () => {
  it("lists the tests of the measure with their checks and last run", async () => {
    setup({
      tests: [
        createMockMeasureTest({
          id: 1,
          measure_id: MEASURE_ID,
          name: "Refunds are not counted",
          expectations: [
            createMockDataTestEqualsExpectation(),
            createMockDataTestEmptyExpectation(),
          ],
          last_run: createMockDataTestRun({
            test_type: "measure",
            status: "passed",
          }),
        }),
        createMockMeasureTest({
          id: 2,
          measure_id: MEASURE_ID,
          name: "Pending orders are not counted",
          last_run: createMockDataTestRun({
            id: 2,
            test_type: "measure",
            status: "failed",
          }),
        }),
        createMockMeasureTest({
          id: 3,
          measure_id: MEASURE_ID,
          name: "Null totals are skipped",
        }),
      ],
    });

    const passedRow = await findRow("Refunds are not counted");
    expect(within(passedRow).getByText("2")).toBeInTheDocument();
    expect(within(passedRow).getByText(/Last run/)).toBeInTheDocument();

    const failedRow = await findRow("Pending orders are not counted");
    expect(within(failedRow).getByText(/Failed/)).toBeInTheDocument();

    const neverRunRow = await findRow("Null totals are skipped");
    expect(
      within(neverRunRow).queryByText(/Last run|Failed/),
    ).not.toBeInTheDocument();
  });

  it("asks for the tests of this measure, also when it is archived", async () => {
    setup();

    expect(await screen.findByText("No tests yet")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/measure-test", {
        method: "GET",
        query: {
          "measure-id": String(MEASURE_ID),
          "include-archived": "true",
        },
      }),
    ).toBe(true);
  });

  it("links to exploring a measure that has one aggregation", async () => {
    setup({ definition: COUNT_DEFINITION });

    await userEvent.click(
      await screen.findByRole("button", { name: "Measure actions" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: /Explore/ }),
    ).toHaveAttribute("href", `/explore?measureId=${MEASURE_ID}`);
  });

  it.each([
    { name: "no aggregation", definition: undefined },
    { name: "two aggregations", definition: TWO_AGGREGATIONS_DEFINITION },
  ])(
    "doesn't link to exploring a measure with $name",
    async ({ definition }) => {
      setup({ definition });

      await userEvent.click(
        await screen.findByRole("button", { name: "Measure actions" }),
      );

      expect(
        await screen.findByRole("menuitem", { name: /Remove/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Explore/ }),
      ).not.toBeInTheDocument();
    },
  );

  it("shows a loading indicator while the tests load", async () => {
    setup({ listRequest: "slow" });

    expect(await screen.findByTestId("measure-test-list")).toBeInTheDocument();
    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByText("No tests yet")).not.toBeInTheDocument();
  });

  it("shows the error when the tests can't be loaded", async () => {
    setup({ listRequest: "fails" });

    expect(
      await screen.findByText("The tests could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows the Tests tab of the measure as selected", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("runs a test from the row menu and reloads the list", async () => {
    setup({
      tests: [
        createMockMeasureTest({
          id: 1,
          measure_id: MEASURE_ID,
          name: "Refunds",
        }),
      ],
    });
    setupRunDataTestEndpoint("measure", 1, {
      status: "passed",
      expectations: [],
      tables: {},
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/ee/measure-test/1/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/measure-test", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("opens a test of a published table measure when its row is clicked", async () => {
    const { router } = setup({
      tests: [
        createMockMeasureTest({
          id: 5,
          measure_id: MEASURE_ID,
          name: "Refunds",
        }),
      ],
    });

    await userEvent.click(await screen.findByText("Refunds"));

    expect(router?.location.pathname).toBe(
      `${PUBLISHED_TABLE_TEST_LIST_PATH}/5`,
    );
  });

  it("links to the runs of a test from the row menu", async () => {
    setup({
      tests: [
        createMockMeasureTest({
          id: 5,
          measure_id: MEASURE_ID,
          name: "Refunds",
        }),
      ],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));

    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toHaveAttribute("href", `${PUBLISHED_TABLE_TEST_LIST_PATH}/5/runs`);
  });

  it("keeps a data model measure test inside the data model", async () => {
    const { router } = setup({
      location: "data-model",
      tests: [
        createMockMeasureTest({
          id: 5,
          measure_id: MEASURE_ID,
          name: "Refunds",
        }),
      ],
    });

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    await userEvent.click(await screen.findByText("Refunds"));

    expect(router?.location.pathname).toBe(`${DATA_MODEL_TEST_LIST_PATH}/5`);
  });

  it("says not found when the database id in the URL is not a number", async () => {
    setup({
      initialRoute: `/data-studio/data/database/abc/schema/abc:PUBLIC/table/${TABLE_ID}/measures/${MEASURE_ID}/tests`,
      tests: [
        createMockMeasureTest({
          id: 5,
          measure_id: MEASURE_ID,
          name: "Refunds",
        }),
      ],
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("row", { name: /Refunds/ }),
    ).not.toBeInTheDocument();
  });

  it('offers "View runs" and not "Run test" when the user can run none of the tests', async () => {
    setup({
      tests: [
        createMockMeasureTest({
          id: 1,
          measure_id: MEASURE_ID,
          name: "Refunds",
          can_run: false,
        }),
      ],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Run test/ }),
    ).not.toBeInTheDocument();
  });

  it("offers to run a test only in the rows of tests the user can run", async () => {
    setup({
      tests: [
        createMockMeasureTest({
          id: 1,
          measure_id: MEASURE_ID,
          name: "Refunds",
          can_run: true,
        }),
        createMockMeasureTest({
          id: 2,
          measure_id: MEASURE_ID,
          name: "Discounts",
          can_run: false,
        }),
      ],
    });

    const runnableRow = await findRow("Refunds");
    const refusedRow = await findRow("Discounts");
    await userEvent.click(within(runnableRow).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /Run test/ }),
    ).toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
    await waitFor(() =>
      expect(screen.queryAllByRole("menuitem")).toHaveLength(0),
    );

    await userEvent.click(within(refusedRow).getByLabelText("Test options"));
    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Run test/ }),
    ).not.toBeInTheDocument();
  });
});

function findRow(name: string) {
  return screen.findByRole("row", { name: new RegExp(name) });
}
