import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupListSegmentTestsEndpoint,
  setupListSegmentTestsEndpointError,
  setupRunSegmentTestEndpoint,
  setupSchemaEndpoints,
  setupSegmentEndpoint,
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
import type { SegmentTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRun,
  createMockDatabase,
  createMockSegment,
  createMockSegmentTest,
  createMockTable,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  DataModelSegmentTestListPage,
  PublishedTableSegmentTestListPage,
} from "./SegmentTestListPage";

const DATABASE_ID = 1;
const TABLE_ID = 42;
const SEGMENT_ID = 7;
const DATA_MODEL_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
  segmentId: SEGMENT_ID,
};

const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  tests?: SegmentTest[];
  isArchived?: boolean;
  location?: "published-table" | "data-model";
  initialRoute?: string;
  listRequest?: "succeeds" | "fails" | "slow";
};

function setup({
  tests = [],
  isArchived = false,
  location = "published-table",
  initialRoute,
  listRequest = "succeeds",
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({
    id: DATABASE_ID,
  });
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
  setupSegmentEndpoint(
    createMockSegment({
      id: SEGMENT_ID,
      name: "Paid orders",
      table_id: TABLE_ID,
      archived: isArchived,
    }),
  );
  if (listRequest === "fails") {
    setupListSegmentTestsEndpointError("The tests could not be loaded");
  } else if (listRequest === "slow") {
    setupListSegmentTestsEndpoint(tests, { delay: SLOW_RESPONSE_DELAY });
  } else {
    setupListSegmentTestsEndpoint(tests);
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
        path="/data-studio/library/tables/:tableId/segments/:segmentId/tests"
        element={<PublishedTableSegmentTestListPage />}
      />
      <Route
        path="/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests"
        element={<DataModelSegmentTestListPage />}
      />
    </>,
    {
      withRouter: true,
      initialRoute:
        initialRoute ??
        (location === "data-model"
          ? Urls.dataStudioDataModelSegmentTestList(DATA_MODEL_PARAMS)
          : Urls.dataStudioPublishedTableSegmentTestList(TABLE_ID, SEGMENT_ID)),
      storeInitialState,
    },
  );
  return { router };
}

describe("SegmentTestListPage", () => {
  it("lists the tests of the segment with their checks and last run", async () => {
    setup({
      tests: [
        createMockSegmentTest({
          id: 1,
          segment_id: SEGMENT_ID,
          name: "Refunds are excluded",
          expectations: [
            createMockDataTestEqualsExpectation(),
            createMockDataTestEmptyExpectation(),
          ],
          last_run: createMockDataTestRun({
            test_type: "segment",
            status: "passed",
          }),
        }),
        createMockSegmentTest({
          id: 2,
          segment_id: SEGMENT_ID,
          name: "Pending orders are excluded",
          last_run: createMockDataTestRun({
            id: 2,
            test_type: "segment",
            status: "failed",
          }),
        }),
        createMockSegmentTest({
          id: 3,
          segment_id: SEGMENT_ID,
          name: "Null totals are excluded",
        }),
      ],
    });

    const passedRow = await findRow("Refunds are excluded");
    expect(within(passedRow).getByText("2")).toBeInTheDocument();
    expect(within(passedRow).getByText(/Last run/)).toBeInTheDocument();

    const failedRow = await findRow("Pending orders are excluded");
    expect(within(failedRow).getByText(/Failed/)).toBeInTheDocument();

    const neverRunRow = await findRow("Null totals are excluded");
    expect(
      within(neverRunRow).queryByText(/Last run|Failed/),
    ).not.toBeInTheDocument();
  });

  it("asks for the tests of this segment, also when it is archived", async () => {
    setup({ isArchived: true });

    expect(await screen.findByText("No tests yet")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/segment-test", {
        method: "GET",
        query: {
          "segment-id": String(SEGMENT_ID),
          "include-archived": "true",
        },
      }),
    ).toBe(true);
  });

  it("says not found when the database id of the URL is malformed", async () => {
    setup({
      tests: [
        createMockSegmentTest({
          id: 1,
          segment_id: SEGMENT_ID,
          name: "Refunds",
        }),
      ],
      initialRoute: Urls.dataStudioDataModelSegmentTestList(
        DATA_MODEL_PARAMS,
      ).replace(`/database/${DATABASE_ID}/`, "/database/not-a-number/"),
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("row", { name: /Refunds/ }),
    ).not.toBeInTheDocument();
  });

  it.each([
    {
      id: "table id",
      location: "data model",
      initialRoute: Urls.dataStudioDataModelSegmentTestList(
        DATA_MODEL_PARAMS,
      ).replace(`/table/${TABLE_ID}/`, "/table/not-a-number/"),
    },
    {
      id: "segment id",
      location: "data model",
      initialRoute: Urls.dataStudioDataModelSegmentTestList(
        DATA_MODEL_PARAMS,
      ).replace(`/segments/${SEGMENT_ID}/`, "/segments/not-a-number/"),
    },
    {
      id: "table id",
      location: "published table",
      initialRoute: Urls.dataStudioPublishedTableSegmentTestList(
        TABLE_ID,
        SEGMENT_ID,
      ).replace(`/tables/${TABLE_ID}/`, "/tables/not-a-number/"),
    },
    {
      id: "segment id",
      location: "published table",
      initialRoute: Urls.dataStudioPublishedTableSegmentTestList(
        TABLE_ID,
        SEGMENT_ID,
      ).replace(`/segments/${SEGMENT_ID}/`, "/segments/not-a-number/"),
    },
  ])(
    "says not found when the $id of a $location URL is malformed",
    async ({ initialRoute }) => {
      setup({
        tests: [
          createMockSegmentTest({
            id: 1,
            segment_id: SEGMENT_ID,
            name: "Refunds",
          }),
        ],
        initialRoute,
      });

      expect(await screen.findByText("Not found.")).toBeInTheDocument();
      expect(
        screen.queryByRole("row", { name: /Refunds/ }),
      ).not.toBeInTheDocument();
    },
  );

  it("shows a loading indicator while the tests load", async () => {
    setup({ listRequest: "slow" });

    expect(await screen.findByTestId("segment-test-list")).toBeInTheDocument();
    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByText("No tests yet")).not.toBeInTheDocument();
  });

  it("shows the error when the tests can't be loaded", async () => {
    setup({ listRequest: "fails" });

    expect(
      await screen.findByText("The tests could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows the Tests tab of the segment as selected", async () => {
    setup();

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("runs a test from the row menu and reloads the list", async () => {
    setup({
      tests: [
        createMockSegmentTest({
          id: 1,
          segment_id: SEGMENT_ID,
          name: "Refunds",
        }),
      ],
    });
    setupRunSegmentTestEndpoint(1, {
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
        fetchMock.callHistory.called("path:/api/ee/segment-test/1/run", {
          method: "POST",
        }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("path:/api/ee/segment-test", {
          method: "GET",
        }),
      ).toHaveLength(2);
    });
  });

  it("opens a test of a published table segment when its row is clicked", async () => {
    const { router } = setup({
      tests: [
        createMockSegmentTest({
          id: 5,
          segment_id: SEGMENT_ID,
          name: "Refunds",
        }),
      ],
    });

    await userEvent.click(await screen.findByText("Refunds"));

    expect(router?.location.pathname).toBe(
      Urls.dataTest(
        Urls.dataStudioPublishedTableSegment(TABLE_ID, SEGMENT_ID),
        5,
      ),
    );
  });

  it("links to the runs of a test from the row menu", async () => {
    setup({
      tests: [
        createMockSegmentTest({
          id: 5,
          segment_id: SEGMENT_ID,
          name: "Refunds",
        }),
      ],
    });

    const row = await findRow("Refunds");
    await userEvent.click(within(row).getByLabelText("Test options"));

    expect(
      await screen.findByRole("menuitem", { name: /View runs/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRuns(
        Urls.dataTest(
          Urls.dataStudioPublishedTableSegment(TABLE_ID, SEGMENT_ID),
          5,
        ),
      ),
    );
  });

  it("keeps a data model segment test inside the data model", async () => {
    const { router } = setup({
      location: "data-model",
      tests: [
        createMockSegmentTest({
          id: 5,
          segment_id: SEGMENT_ID,
          name: "Refunds",
        }),
      ],
    });

    expect(await screen.findByRole("tab", { name: "Tests" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    await userEvent.click(await screen.findByText("Refunds"));

    expect(router?.location.pathname).toBe(
      Urls.dataTest(Urls.dataStudioDataModelSegment(DATA_MODEL_PARAMS), 5),
    );
  });

  it('offers "View runs" and not "Run test" when the user can run none of the tests', async () => {
    setup({
      tests: [
        createMockSegmentTest({
          id: 1,
          segment_id: SEGMENT_ID,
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
        createMockSegmentTest({
          id: 1,
          segment_id: SEGMENT_ID,
          name: "Refunds",
          can_run: true,
        }),
        createMockSegmentTest({
          id: 2,
          segment_id: SEGMENT_ID,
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
