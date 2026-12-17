import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
} from "__support__/server-mocks";
import { PERMISSION_ERROR } from "__support__/server-mocks/constants";
import { act, screen, waitFor, within } from "__support__/ui";
import * as Urls from "metabase/urls";
import type { MeasureTest, SegmentTest } from "metabase-types/api";
import {
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDataTestRun,
} from "metabase-types/api/mocks";

import {
  DATABASE_ID,
  FORBIDDEN_ITEM_ID,
  ITEM_ID,
  MISSING_TEST_ID,
  OTHER_TABLE_ID,
  SLOW_RESPONSE_DELAY,
  SLOW_TEST_ID,
  TABLE_ID,
  TABLE_ITEM_FIXTURES,
  TEST_ID,
  type TableItemLocation,
  getItemUrl,
  renderTableItemTestPage,
  setupTableItemEndpoints,
} from "./setup";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

type SetupOpts = {
  test?: SegmentTest | MeasureTest;
  tableMetadataError?: string;
  location?: TableItemLocation;
  initialRoute?: string;
  reloadError?: string;
  runError?: {
    status: number;
    body: { message: string; "error-code": string };
  };
};

describe.each(TABLE_ITEM_FIXTURES)("$kind test overview page", (fixture) => {
  const { kind, itemName } = fixture;
  const testPath = `path:/api/ee/${kind}-test/${TEST_ID}`;

  function setup({
    test = fixture.createTest({ name: "Refunds are not counted" }),
    tableMetadataError,
    location,
    initialRoute,
    reloadError,
    runError,
  }: SetupOpts = {}) {
    setupTableItemEndpoints(fixture, { tableMetadataError });
    if (reloadError) {
      setupGetDataTestEndpoint(kind, test, { repeat: 1 });
      setupGetDataTestEndpointError(kind, test.id, {
        status: 500,
        body: reloadError,
      });
    } else {
      setupGetDataTestEndpoint(kind, test);
    }
    setupGetDataTestEndpointError(kind, MISSING_TEST_ID, {
      status: 404,
      body: "No such test",
    });
    setupGetDataTestEndpoint(kind, fixture.createTest({ id: SLOW_TEST_ID }), {
      delay: SLOW_RESPONSE_DELAY,
    });
    if (runError) {
      setupRunDataTestEndpointError(kind, test.id, runError);
    } else {
      setupRunDataTestEndpoint(kind, test.id, {
        status: "passed",
        expectations: [],
        tables: {},
      });
    }

    return renderTableItemTestPage(
      fixture,
      "overview",
      initialRoute ?? Urls.dataTest(getItemUrl(fixture, location), test.id),
    );
  }

  it(`shows the test name with breadcrumbs back to the ${kind} tests and the table ${fixture.itemsPath}`, async () => {
    setup();

    expect(await screen.findAllByText("Refunds are not counted")).toHaveLength(
      2,
    );
    expect(await screen.findByRole("link", { name: itemName })).toHaveAttribute(
      "href",
      Urls.dataTestList(fixture.getPublishedItemUrl()),
    );
    expect(screen.getByRole("link", { name: "Orders" })).toHaveAttribute(
      "href",
      fixture.getPublishedListUrl(),
    );
  });

  it(`shows data model breadcrumbs for a data model ${kind} test`, async () => {
    setup({ location: "data-model" });

    expect(await screen.findByRole("link", { name: itemName })).toHaveAttribute(
      "href",
      Urls.dataTestList(fixture.getDataModelItemUrl()),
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
        tab: fixture.itemsPath,
      }),
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.dataTestRuns(Urls.dataTest(fixture.getDataModelItemUrl(), TEST_ID)),
    );
  });

  it(`says not found when the test belongs to another ${kind}`, async () => {
    setup({ test: fixture.createTest({ itemId: ITEM_ID + 1 }) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Run this test" }),
    ).not.toBeInTheDocument();
  });

  it(`says not found when the URL names a table other than the ${kind}'s`, async () => {
    setup({
      initialRoute: Urls.dataTest(
        fixture.getPublishedItemUrl(OTHER_TABLE_ID),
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
      initialRoute: `${Urls.dataTestList(fixture.getPublishedItemUrl())}/nope`,
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says not found when the database id in the URL is not a number", async () => {
    setup({
      initialRoute: `/data-studio/data/database/abc/schema/abc:PUBLIC/table/${TABLE_ID}/${fixture.itemsPath}/${ITEM_ID}/tests/${TEST_ID}`,
    });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(fetchMock.callHistory.called(testPath)).toBe(false);
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({
      initialRoute: Urls.dataTest(
        fixture.getPublishedItemUrl(),
        MISSING_TEST_ID,
      ),
    });

    expect(await screen.findByText("No such test")).toBeInTheDocument();
  });

  it(`shows the error when the ${kind} can't be loaded`, async () => {
    setup({
      initialRoute: Urls.dataTest(
        fixture.getPublishedItemUrl(TABLE_ID, FORBIDDEN_ITEM_ID),
        TEST_ID,
      ),
    });

    expect(await screen.findByText(PERMISSION_ERROR)).toBeInTheDocument();
  });

  it(`shows the error when the ${kind}'s table can't be loaded`, async () => {
    setup({ tableMetadataError: "The table could not be loaded" });

    expect(
      await screen.findByText("The table could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({
      initialRoute: Urls.dataTest(fixture.getPublishedItemUrl(), SLOW_TEST_ID),
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId(`${kind}-test-overview`),
    ).not.toBeInTheDocument();
  });

  it(`shows a loading indicator, not the previous test, while another test of the ${kind} loads`, async () => {
    const { router } = setup();
    expect(
      await screen.findAllByText("Refunds are not counted"),
    ).not.toHaveLength(0);

    act(() => {
      router?.navigate(
        Urls.dataTest(fixture.getPublishedItemUrl(), SLOW_TEST_ID),
      );
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByTestId(`${kind}-test-overview`),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("Refunds are not counted"),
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

  it(`shows the error when the test can't be reloaded after its ${kind} is updated`, async () => {
    const { store } = setup({ reloadError: "The test could not be reloaded" });
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await fixture.updateItem(store);
    });

    expect(
      await screen.findByText("The test could not be reloaded"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
  });

  it(`reloads the test when its ${kind} is updated`, async () => {
    const { store } = setup();
    await screen.findByRole("button", { name: /Run now/ });

    await act(async () => {
      await fixture.updateItem(store);
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(testPath, { method: "GET" }),
      ).toHaveLength(2);
    });
  });

  it("says when the test has never run", async () => {
    setup();

    expect(
      await screen.findByText("This test hasn't been run before."),
    ).toBeInTheDocument();
  });

  it("links the failure to its exact run and keeps history in the Runs tab", async () => {
    setup({
      test: fixture.createTest({
        last_run: createMockDataTestRun({
          id: 7,
          test_type: kind,
          status: "failed",
        }),
      }),
    });

    const testUrl = Urls.dataTest(fixture.getPublishedItemUrl(), TEST_ID);
    expect(await screen.findByText(/Last run failed/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View run" })).toHaveAttribute(
      "href",
      Urls.dataTestRun(testUrl, 7),
    );
    expect(screen.getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "href",
      Urls.dataTestRuns(testUrl),
    );
  });

  it("runs the test and reloads it", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_trigger_manual_run",
      event_detail: kind,
      target_id: TEST_ID,
      triggered_from: "test_overview",
    });

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(`${testPath}/run`, { method: "POST" }),
      ).toBe(true);
    });
    await waitFor(() => {
      expect(fetchMock.callHistory.calls(testPath)).toHaveLength(2);
    });
  });

  it("reloads the test after a run that ends in an error", async () => {
    setup({
      runError: {
        status: 422,
        body: {
          message: "A test input could not be created.",
          "error-code": `${kind}-test.setup-failed`,
        },
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(testPath, { method: "GET" }),
      ).toHaveLength(2);
    });
  });

  it("enables running for users who can run the test", async () => {
    setup();

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeEnabled();
  });

  it("disables running for users who can't run the test", async () => {
    setup({ test: fixture.createTest({ can_run: false }) });

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeDisabled();
  });

  it(`shows the time the ${kind} reads as the current time`, async () => {
    setup({ test: fixture.createTest({ now: "2026-10-13T00:00:00Z" }) });

    const region = await screen.findByRole("region", { name: "Current time" });
    expect(
      within(region).getByText(fixture.nowDescription),
    ).toBeInTheDocument();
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

  it("shows the rows that stand in for the input tables", async () => {
    setup({
      test: fixture.createTest({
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
      within(inputs).getByText(fixture.inputsDescription),
    ).toBeInTheDocument();
    const orders = within(inputs).getByLabelText("public.orders");
    expect(within(orders).getByText("2 rows")).toBeInTheDocument();
    expect(within(orders).getByText("refunded")).toBeInTheDocument();
  });

  it(`shows the checks on the output of the ${kind}`, async () => {
    setup({
      test: fixture.createTest({
        expectations: [
          createMockDataTestEqualsExpectation({
            name: "the total is 10",
            columns: [{ name: "result", cast_type: "numeric" }],
            rows: [{ result: 10 }],
          }),
          createMockDataTestEmptyExpectation({
            name: "the total is not negative",
            sql: "SELECT * FROM {{output}} WHERE result < 0",
          }),
        ],
      }),
    });

    const output = await screen.findByRole("region", { name: "Output" });
    expect(
      within(output).getByText(fixture.outputDescription),
    ).toBeInTheDocument();

    const equals = within(output).getByLabelText("the total is 10");
    expect(
      within(equals).getByText("Must hold exactly these rows"),
    ).toBeInTheDocument();
    expect(within(equals).getByText("10")).toBeInTheDocument();

    const empty = within(output).getByLabelText("the total is not negative");
    expect(
      await within(empty).findByText(/WHERE result < 0/),
    ).toBeInTheDocument();
  });
});
