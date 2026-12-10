import fetchMock from "fetch-mock";

import {
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
} from "__support__/server-mocks";
import type { MockResponse } from "__support__/server-mocks/types";
import { act, screen, waitFor, within } from "__support__/ui";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import type { DataTestRunDetail } from "metabase-types/api";
import { createMockDataTestRunDetail } from "metabase-types/api/mocks";

import {
  TABLE_ITEM_FIXTURES,
  TEST_ID,
  type TableItemLocation,
  getItemUrl,
  renderTableItemTestPage,
  setupTableItemEndpoints,
} from "./setup";

const RUN_ID = 9;

type SetupOpts = {
  location?: TableItemLocation;
  run?: DataTestRunDetail;
  runResponse?: MockResponse<DataTestRunDetail>;
  runError?: { status: number; body: string };
};

describe.each(TABLE_ITEM_FIXTURES)("$kind test run page", (fixture) => {
  const { kind, itemName } = fixture;
  const RUN = createMockDataTestRunDetail({
    id: RUN_ID,
    test_type: kind,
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

  function setup({
    location,
    run = RUN,
    runResponse = run,
    runError,
  }: SetupOpts = {}) {
    setupTableItemEndpoints(fixture);
    setupGetDataTestEndpoint(kind, fixture.createTest({ name: "Refunds" }));
    if (runError !== undefined) {
      setupGetDataTestRunEndpointWithError(run.id, runError);
    } else {
      setupGetDataTestRunEndpoint(run, runResponse);
    }

    renderTableItemTestPage(
      fixture,
      "run",
      Urls.dataTestRun(
        Urls.dataTest(getItemUrl(fixture, location), TEST_ID),
        run.id,
      ),
    );
  }

  afterEach(() => {
    jest.useRealTimers();
  });

  it(`shows the stored result of a run of the ${kind} test`, async () => {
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

  it.each<{ description: string; location: TableItemLocation }>([
    { description: "published table", location: "published-table" },
    { description: "data model table", location: "data-model" },
  ])(
    `links back to the runs and the ${kind} of a $description`,
    async ({ location }) => {
      setup({ location });
      const itemUrl = getItemUrl(fixture, location);

      const breadcrumbs = within(
        await screen.findByTestId(`${kind}-test-header`),
      ).getByTestId("data-studio-breadcrumbs");
      expect(
        await within(breadcrumbs).findByRole("link", { name: "Runs" }),
      ).toHaveAttribute(
        "href",
        Urls.dataTestRuns(Urls.dataTest(itemUrl, TEST_ID)),
      );
      const page = screen.getByTestId("data-test-run");
      expect(
        await within(page).findByRole("link", { name: itemName }),
      ).toHaveAttribute("href", itemUrl);
    },
  );

  it("shows the run in the title and links the breadcrumbs to the test and its runs", async () => {
    setup();
    const testUrl = Urls.dataTest(fixture.getPublishedItemUrl(), TEST_ID);

    const header = await screen.findByTestId(`${kind}-test-header`);
    const breadcrumbs = within(header).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Refunds" }),
    ).toHaveAttribute("href", testUrl);
    expect(
      within(breadcrumbs).getByRole("link", { name: "Runs" }),
    ).toHaveAttribute("href", Urls.dataTestRuns(testUrl));
    expect(within(breadcrumbs).getByText(/^Run from /)).toBeInTheDocument();
    expect(within(header).getAllByText(/^Run from /)).toHaveLength(2);
  });

  it("shows no tabs on the run page", async () => {
    setup();

    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId(`${kind}-test-header`)).getAllByText(
        /Run from/,
      ),
    ).toHaveLength(2);
    expect(screen.queryAllByRole("tab")).toHaveLength(0);
  });

  it.each([
    { description: "another test", test_type: kind, test_id: TEST_ID + 1 },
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
