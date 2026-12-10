import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetTestSuiteEndpoint,
  setupGetTestSuiteRunEndpoint,
  setupRunTestSuiteEndpoint,
  setupRunTestSuiteEndpointError,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type {
  Measure,
  MeasureTest,
  TestSuite,
  TestSuiteRun,
} from "metabase-types/api";
import {
  createMockMeasure,
  createMockMeasureTest,
  createMockTestSuite,
  createMockTestSuiteLastRun,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
} from "metabase-types/api/mocks";

import { TestSuiteOverviewPage } from "./TestSuiteOverviewPage";
import {
  PAID_ORDERS_TEST,
  REFUNDS_TEST,
  setupSuiteTestCatalog,
} from "./test-utils";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

type SetupOpts = {
  suite: TestSuite;
  lastRun?: TestSuiteRun;
  measureTests?: MeasureTest[];
  measures?: Measure[];
  initialRoute?: string;
};

function setup({
  suite,
  lastRun,
  measureTests,
  measures,
  initialRoute = Urls.dataStudioTestSuite(suite.id),
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupSuiteTestCatalog({ measureTests, measures });
  setupGetTestSuiteEndpoint(suite);
  if (lastRun !== undefined) {
    setupGetTestSuiteRunEndpoint(lastRun);
  }
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-suites/:suiteId"
        element={
          <>
            <TestSuiteOverviewPage />
            <UndoListing />
          </>
        }
      />
      <Route path="*" element={<div>Other page</div>} />
    </>,
    { withRouter: true, initialRoute },
  );
}

const MEMBERS = [
  createMockTestSuiteMember({
    test_entity_id: PAID_ORDERS_TEST.entity_id,
    test_id: PAID_ORDERS_TEST.id,
    name: PAID_ORDERS_TEST.name,
    position: 0,
  }),
  createMockTestSuiteMember({
    test_entity_id: REFUNDS_TEST.entity_id,
    test_id: REFUNDS_TEST.id,
    name: REFUNDS_TEST.name,
    position: 1,
  }),
  createMockTestSuiteMember({
    test_entity_id: "hidden-test",
    status: "unreadable",
    test_id: undefined,
    name: undefined,
    position: 2,
  }),
];

const LAST_RUN = createMockTestSuiteRun({
  id: 7,
  status: "failed",
  members: [
    createMockTestSuiteRunStoredMember({
      test_entity_id: PAID_ORDERS_TEST.entity_id,
      status: "passed",
      data_test_run_id: 70,
    }),
    createMockTestSuiteRunStoredMember({
      test_entity_id: REFUNDS_TEST.entity_id,
      status: "failed",
      data_test_run_id: 71,
    }),
  ],
});

const SUITE = createMockTestSuite({
  id: 1,
  name: "Nightly smoke",
  members: MEMBERS,
  last_run: createMockTestSuiteLastRun({
    id: LAST_RUN.id,
    status: "failed",
    end_time: new Date().toISOString(),
  }),
});

function getResultCell(testName: string | RegExp) {
  const row = screen.getByRole("row", { name: testName });
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent);
  return within(row).getAllByRole("gridcell")[headers.indexOf("Last result")];
}

describe("TestSuiteOverviewPage", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("asks for the tests of archived subjects too", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    await screen.findByRole("row", { name: /Keeps only paid orders/ });
    ["card-test", "segment-test", "action-test", "measure-test"].forEach(
      (path) =>
        expect(
          fetchMock.callHistory.called(`path:/api/ee/${path}`, {
            method: "GET",
            query: { "include-archived": "true" },
          }),
        ).toBe(true),
    );
  });

  it("names a test it has no link for with the name from the suite", async () => {
    setup({
      suite: {
        ...SUITE,
        last_run: null,
        members: [
          createMockTestSuiteMember({
            test_type: "card",
            test_entity_id: "unlisted-test",
            test_id: 3,
            name: "Counts active customers",
          }),
        ],
      },
    });

    const row = await screen.findByRole("row", {
      name: /Counts active customers/,
    });
    expect(row).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /Counts active customers/ }),
    ).not.toBeInTheDocument();
  });

  it("updates the run and the results when a run in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const startedRun = {
      ...LAST_RUN,
      status: "started" as const,
      members: null,
    };
    setup({
      suite: {
        ...SUITE,
        last_run: createMockTestSuiteLastRun({
          id: LAST_RUN.id,
          status: "started",
        }),
      },
      lastRun: startedRun,
    });
    expect(
      await screen.findByRole("button", { name: /Running now/ }),
    ).toBeDisabled();

    setupGetTestSuiteEndpoint(SUITE);
    setupGetTestSuiteRunEndpoint(LAST_RUN);
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeEnabled();
    await waitFor(() =>
      expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
        "Failed",
      ),
    );
  });

  it("says a suite with an id that isn't a number is not found", async () => {
    setup({ suite: SUITE, initialRoute: "/data-studio/test-suites/abc" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says when the last run failed and links to the runs", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    expect(
      await screen.findByText(/Last run failed a few seconds ago/),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "See all runs" })).toHaveAttribute(
      "href",
      Urls.dataStudioTestSuiteRuns(SUITE.id),
    );
  });

  it("lists the tests with the result each had in the last run", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    await screen.findByRole("row", { name: /Keeps only paid orders/ });
    expect(getResultCell(/Keeps only paid orders/)).toHaveTextContent("Passed");
    expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
      "Failed",
    );
    expect(getResultCell(/A test you can't see/)).toHaveTextContent("—");
  });

  it("links each test to its run from the last suite run", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    expect(
      await screen.findByRole("link", { name: /Counts refunds as revenue/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRun(Urls.transformTest(10, REFUNDS_TEST.id), 71),
    );
  });

  it("links a measure test to its page and names its measure", async () => {
    const measure = createMockMeasure({
      id: 30,
      table_id: 40,
      name: "Gross revenue",
    });
    const measureTest = createMockMeasureTest({
      id: 5,
      entity_id: "gross-revenue-test",
      name: "Sums gross revenue",
      measure_id: measure.id,
    });
    setup({
      suite: createMockTestSuite({
        id: 1,
        last_run: null,
        members: [
          createMockTestSuiteMember({
            test_type: "measure",
            test_entity_id: measureTest.entity_id,
            test_id: measureTest.id,
            name: measureTest.name,
          }),
        ],
      }),
      measureTests: [measureTest],
      measures: [measure],
    });

    expect(
      await screen.findByRole("link", { name: /Sums gross revenue/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTest(
        Urls.dataStudioPublishedTableMeasure(measure.table_id, measure.id),
        measureTest.id,
      ),
    );
    expect(
      await screen.findByRole("row", { name: /Gross revenue/ }),
    ).toBeInTheDocument();
  });

  it("says the suite never ran when it has no last run", async () => {
    setup({ suite: { ...SUITE, last_run: null } });

    expect(
      await screen.findByText("This suite hasn't been run before."),
    ).toBeInTheDocument();
    await screen.findByRole("row", { name: /Keeps only paid orders/ });
    expect(getResultCell(/Keeps only paid orders/)).toHaveTextContent("—");
  });

  it("shows an error when the last run can't be loaded", async () => {
    fetchMock.get(`path:/api/ee/test-suite/${SUITE.id}/runs/${LAST_RUN.id}`, {
      status: 500,
      body: { message: "The run couldn't be loaded." },
    });
    setup({ suite: SUITE });

    expect(
      await screen.findByText("The run couldn't be loaded."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("row")).not.toBeInTheDocument();
  });

  it("runs the suite, tracks the run and shows its results", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    await screen.findByRole("row", { name: /Counts refunds as revenue/ });
    expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent("—");
    setupGetTestSuiteEndpoint(SUITE);
    setupGetTestSuiteRunEndpoint(LAST_RUN);
    setupRunTestSuiteEndpoint({
      id: 8,
      suite_id: SUITE.id,
      status: "passed",
      members: [],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/test-suite/${SUITE.id}/run`),
      ).toHaveLength(1),
    );
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_trigger_manual_run",
      target_id: SUITE.id,
      triggered_from: "suite_overview",
    });
    await waitFor(() =>
      expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
        "Failed",
      ),
    );
    expect(screen.getByText(/Last run failed/)).toBeInTheDocument();
  });

  it("shows the server's reason when the suite can't run", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    setupRunTestSuiteEndpointError(SUITE.id, 403, {
      message: "You don't have permissions to do that.",
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText(
        "The suite run failed: You don't have permissions to do that.",
      ),
    ).toBeInTheDocument();
  });
});
