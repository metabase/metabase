import fetchMock from "fetch-mock";

import {
  setupGetTestSuiteEndpoint,
  setupGetTestSuiteRunEndpoint,
  setupSegmentEndpoint,
} from "__support__/server-mocks";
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
import type { TestSuite, TestSuiteRun } from "metabase-types/api";
import {
  createMockSegment,
  createMockTestSuite,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
  createMockUnavailableTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteRunPage } from "./TestSuiteRunPage";
import {
  PAID_ORDERS_TEST,
  PAID_ORDERS_TRANSFORM_ID,
  REFUNDS_TEST,
  setupSuiteSubjects,
} from "./test-utils";

const SUITE = createMockTestSuite({
  id: 1,
  name: "Nightly smoke",
  members: [
    { ...PAID_ORDERS_TEST, position: 0 },
    { ...REFUNDS_TEST, position: 1 },
  ],
});

type SetupOpts = {
  run: TestSuiteRun;
  suite?: TestSuite;
  runResponse?: Promise<TestSuiteRun>;
};

function getRunPath(run: TestSuiteRun) {
  return `path:/api/ee/test-suite/${run.suite_id}/runs/${run.id}`;
}

function setup({ run, suite = SUITE, runResponse }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupSuiteSubjects();
  setupGetTestSuiteEndpoint(suite);
  setupGetTestSuiteRunEndpoint(run);
  if (runResponse) {
    fetchMock.modifyRoute(`get-test-suite-run-${run.id}`, {
      response: () => runResponse,
    });
  }
  renderWithProviders(
    <Route
      path="/data-studio/test-suites/:suiteId/runs/:runId"
      element={<TestSuiteRunPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.dataStudioTestSuiteRun(SUITE.id, run.id),
    },
  );
}

describe("TestSuiteRunPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("shows a test's result, and links each test to its run, or to the test when it has none", async () => {
    setup({
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "failed",
        members: [
          createMockTestSuiteRunStoredMember({
            test_entity_id: PAID_ORDERS_TEST.test_entity_id,
            status: "passed",
            data_test_run_id: 90,
          }),
          createMockTestSuiteRunStoredMember({
            test_entity_id: REFUNDS_TEST.test_entity_id,
            status: "refused",
            data_test_run_id: undefined,
            error: { message: "The transform's database isn't supported." },
          }),
        ],
      }),
    });

    const failedRow = await screen.findByRole("row", {
      name: /Counts refunds as revenue/,
    });
    expect(within(failedRow).getByText("Couldn't run")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /Counts refunds as revenue/ }),
    ).toHaveAttribute(
      "href",
      Urls.transformTest(
        { id: PAID_ORDERS_TRANSFORM_ID },
        REFUNDS_TEST.test_id,
      ),
    );
    expect(
      screen.getByRole("link", { name: /Keeps only paid orders/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRun(
        Urls.transformTest(
          { id: PAID_ORDERS_TRANSFORM_ID },
          PAID_ORDERS_TEST.test_id,
        ),
        90,
      ),
    );
    expect(screen.getByRole("region", { name: "Info" })).toHaveTextContent(
      "Test User",
    );
  });

  it("gives different names to a test the reader can't read, a missing test, and a test no longer in the suite", async () => {
    setup({
      suite: {
        ...SUITE,
        members: [
          createMockUnavailableTestSuiteMember({
            test_entity_id: "hidden-test",
            status: "unreadable",
            position: 0,
          }),
          createMockUnavailableTestSuiteMember({
            test_entity_id: "deleted-test",
            status: "missing",
            position: 1,
          }),
        ],
      },
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "failed",
        members: [
          createMockTestSuiteRunStoredMember({
            test_entity_id: "hidden-test",
            status: "failed",
            position: 0,
          }),
          createMockTestSuiteRunStoredMember({
            test_entity_id: "deleted-test",
            status: "error",
            data_test_run_id: undefined,
            position: 1,
          }),
          createMockTestSuiteRunStoredMember({
            test_entity_id: "removed-test",
            status: "forbidden",
            data_test_run_id: undefined,
            position: 2,
          }),
        ],
      }),
    });

    expect(
      await screen.findByRole("row", { name: /A test you can't see/ }),
    ).toHaveTextContent("Failed");
    expect(screen.getByRole("row", { name: /Missing test/ })).toHaveTextContent(
      "Error",
    );
    expect(
      screen.getByRole("row", {
        name: /A test that's no longer in this suite/,
      }),
    ).toHaveTextContent("No access");
  });

  it("shows the run's results once a run in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const run = createMockTestSuiteRun({
      id: 9,
      suite_id: SUITE.id,
      status: "started",
      members: null,
    });
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetTestSuiteRunEndpoint({
      ...run,
      status: "passed",
      members: [
        createMockTestSuiteRunStoredMember({
          test_entity_id: PAID_ORDERS_TEST.test_entity_id,
          status: "passed",
          data_test_run_id: 90,
        }),
      ],
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(
      await screen.findByRole("row", { name: /Keeps only paid orders/ }),
    ).toHaveTextContent("Passed");
    expect(
      screen.queryByText("This run is still in progress."),
    ).not.toBeInTheDocument();
  });

  it("says a run with an id that isn't a number is not found", async () => {
    setupSuiteSubjects();
    setupGetTestSuiteEndpoint(SUITE);
    renderWithProviders(
      <Route
        path="/data-studio/test-suites/:suiteId/runs/:runId"
        element={<TestSuiteRunPage />}
      />,
      {
        withRouter: true,
        initialRoute: `${Urls.dataStudioTestSuiteRuns(SUITE.id)}/abc`,
      },
    );

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("explains that a run that ended with an error has no results", async () => {
    setup({
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "error",
        members: null,
      }),
    });

    expect(
      await screen.findByText(
        "This run ended with an error before it recorded its results.",
      ),
    ).toBeInTheDocument();
  });

  it("explains why a timed-out run has no results", async () => {
    setup({
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "timeout",
        members: null,
      }),
    });

    expect(
      await screen.findByText(
        "This run timed out before its tests finished, so it has no results.",
      ),
    ).toBeInTheDocument();
  });

  it("names a segment test and links it to its run on its table's segment", async () => {
    const segment = createMockSegment({
      id: 40,
      table_id: 50,
      name: "Active customers",
    });
    setupSegmentEndpoint(segment);
    setup({
      suite: {
        ...SUITE,
        members: [
          createMockTestSuiteMember({
            test_type: "segment",
            test_entity_id: "active-segment-test",
            name: "Excludes test accounts",
            test_id: 30,
            subject_id: segment.id,
            table: { id: segment.table_id, db_id: 2, schema: "PUBLIC" },
          }),
        ],
      },
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "failed",
        members: [
          createMockTestSuiteRunStoredMember({
            test_type: "segment",
            test_entity_id: "active-segment-test",
            status: "failed",
            data_test_run_id: 91,
          }),
        ],
      }),
    });

    expect(
      await screen.findByRole("link", { name: /Excludes test accounts/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRun(
        Urls.dataTest(
          Urls.dataStudioDataModelSegment({
            databaseId: 2,
            schemaName: "PUBLIC",
            tableId: segment.table_id,
            segmentId: segment.id,
          }),
          30,
        ),
        91,
      ),
    );
    expect(
      await screen.findByRole("row", { name: /Active customers/ }),
    ).toHaveTextContent("Failed");
  });

  it("stops polling the run once it has ended", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const run = createMockTestSuiteRun({
      id: 9,
      suite_id: SUITE.id,
      status: "started",
      members: null,
    });
    setup({ run });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetTestSuiteRunEndpoint({ ...run, status: "passed", members: [] });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    expect(
      await screen.findByText("This run had no tests"),
    ).toBeInTheDocument();

    const runCallCount = fetchMock.callHistory.calls(getRunPath(run)).length;
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL * 3));
    await act(async () => {
      await Promise.resolve();
    });
    expect(fetchMock.callHistory.calls(getRunPath(run))).toHaveLength(
      runCallCount,
    );
  });

  it("shows that the page is loading until the run has loaded", async () => {
    const run = createMockTestSuiteRun({ id: 9, suite_id: SUITE.id });
    const runResponse = defer<TestSuiteRun>();
    setup({ run, runResponse: runResponse.promise });

    await waitFor(() =>
      expect(fetchMock.callHistory.calls(getRunPath(run))).toHaveLength(1),
    );
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 0));
    });
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Tests" }),
    ).not.toBeInTheDocument();

    runResponse.resolve(run);
    expect(
      await screen.findByRole("region", { name: "Tests" }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });
});
