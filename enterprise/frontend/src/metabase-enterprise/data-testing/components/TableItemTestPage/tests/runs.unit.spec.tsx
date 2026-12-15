import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupListDataTestRunsEndpoint,
  setupRunDataTestEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import * as Urls from "metabase/urls";
import {
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockListDataTestRunsResponse,
} from "metabase-types/api/mocks";

import {
  MISSING_TEST_ID,
  SLOW_RESPONSE_DELAY,
  SLOW_TEST_ID,
  TABLE_ITEM_FIXTURES,
  TEST_ID,
  type TableItemLocation,
  getItemUrl,
  renderTableItemTestPage,
  setupTableItemEndpoints,
} from "./setup";

const RUN_ID = 5;

type SetupOpts = {
  location?: TableItemLocation;
  trailingSlash?: boolean;
  testId?: number;
  canRun?: boolean;
};

describe.each(TABLE_ITEM_FIXTURES)("$kind test runs page", (fixture) => {
  const { kind, itemsPath } = fixture;
  const publishedTableRunUrl = `/data-studio/library/tables/42/${itemsPath}/7/tests/2/runs/5`;
  const dataModelRunUrl = `/data-studio/data/database/1/schema/1:PUBLIC/table/42/${itemsPath}/7/tests/2/runs/5`;

  function setup({
    location,
    trailingSlash = false,
    testId = TEST_ID,
    canRun = true,
  }: SetupOpts = {}) {
    setupTableItemEndpoints(fixture);
    setupGetDataTestEndpoint(
      kind,
      fixture.createTest({ name: "Refunds", can_run: canRun }),
    );
    setupGetDataTestEndpointError(kind, MISSING_TEST_ID, {
      status: 404,
      body: "No such test",
    });
    setupGetDataTestEndpoint(kind, fixture.createTest({ id: SLOW_TEST_ID }), {
      delay: SLOW_RESPONSE_DELAY,
    });
    setupRunDataTestEndpoint(kind, TEST_ID, {
      status: "passed",
      expectations: [],
      tables: {},
    });
    setupListDataTestRunsEndpoint(
      createMockListDataTestRunsResponse({
        data: [
          createMockDataTestRunWithUser({
            id: RUN_ID,
            test_type: kind,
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

    const runsUrl = Urls.dataTestRuns(
      Urls.dataTest(getItemUrl(fixture, location), testId),
    );
    const { router } = renderTableItemTestPage(
      fixture,
      "runs",
      trailingSlash ? `${runsUrl}/` : runsUrl,
    );
    return { router };
  }

  it(`lists the runs of the ${kind} test`, async () => {
    setup();

    const row = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(row).getByText("Failed")).toBeInTheDocument();

    expect(
      fetchMock.callHistory.called("path:/api/ee/data-test-run", {
        method: "GET",
        query: { "test-type": kind, "test-id": String(TEST_ID) },
      }),
    ).toBe(true);
  });

  it("shows a loading indicator while the test loads", async () => {
    setup({ testId: SLOW_TEST_ID });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId(`${kind}-test-runs`)).not.toBeInTheDocument();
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

  it(`opens the page of a run of a published table ${kind} test`, async () => {
    const { router } = setup();

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(publishedTableRunUrl),
    );
  });

  it(`opens the page of a run of a data model ${kind} test`, async () => {
    const { router } = setup({ location: "data-model" });

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute("href", dataModelRunUrl);
    await userEvent.click(screen.getByRole("row", { name: /Ada Admin/ }));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(dataModelRunUrl),
    );
  });

  it("links a run to the URL of its page", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute("href", publishedTableRunUrl);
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
