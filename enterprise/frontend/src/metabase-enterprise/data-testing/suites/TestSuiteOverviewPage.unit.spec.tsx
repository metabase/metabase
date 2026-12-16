import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ReactNode } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardEndpoints,
  setupGetTestSuiteEndpoint,
  setupGetTestSuiteRunEndpoint,
  setupGetTestSuiteRunEndpointError,
  setupListDataTestRunsEndpoint,
  setupListDataTestsEndpoint,
  setupListTestSuiteRunsEndpoint,
  setupRunTestSuiteEndpoint,
  setupRunTestSuiteEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { UndoListing } from "metabase/common/components/UndoListing";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import {
  useListActionTestsQuery,
  useListCardTestsQuery,
  useListDataTestRunsQuery,
  useListMeasureTestsQuery,
  useListSegmentTestsQuery,
  useListTestSuiteRunsQuery,
  useListTransformTestsQuery,
} from "metabase-enterprise/api";
import {
  DATA_TEST_TYPES,
  type Measure,
  type TestSuite,
  type TestSuiteId,
  type TestSuiteRun,
} from "metabase-types/api";
import {
  createMockCard,
  createMockListDataTestRunsResponse,
  createMockMeasure,
  createMockTestSuite,
  createMockTestSuiteLastRun,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
  createMockTokenFeatures,
  createMockUnavailableTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteOverviewPage } from "./TestSuiteOverviewPage";
import {
  PAID_ORDERS_TEST,
  PAID_ORDERS_TRANSFORM_ID,
  REFUNDS_TEST,
  getCell,
  setupSuiteSubjects,
} from "./test-utils";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

type SetupOpts = {
  suite: TestSuite;
  lastRun?: TestSuiteRun;
  measures?: Measure[];
  hasLibrary?: boolean;
  otherContent?: ReactNode;
  initialRoute?: string;
};

function setup({
  suite,
  lastRun,
  measures,
  hasLibrary = false,
  otherContent,
  initialRoute = Urls.dataStudioTestSuite(suite.id),
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  if (hasLibrary) {
    mockSettings({
      "token-features": createMockTokenFeatures({ library: true }),
    });
    setupEnterpriseOnlyPlugin("library");
  }
  setupSuiteSubjects({ measures });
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
            {otherContent}
          </>
        }
      />
      <Route path="*" element={<div>Other page</div>} />
    </>,
    { withRouter: true, initialRoute },
  );
}

function SuiteRunsList({ suiteId }: { suiteId: TestSuiteId }) {
  useListTestSuiteRunsQuery({ id: suiteId, offset: 0, limit: 25 });
  return null;
}

function DataTestLists() {
  useListTransformTestsQuery({});
  useListCardTestsQuery({});
  useListSegmentTestsQuery({});
  useListActionTestsQuery({});
  useListMeasureTestsQuery({});
  useListDataTestRunsQuery({
    "test-type": "transform",
    "test-id": PAID_ORDERS_TEST.test_id,
  });
  return null;
}

const DATA_TEST_LIST_PATHS = [
  "path:/api/ee/transform-test",
  "path:/api/ee/card-test",
  "path:/api/ee/segment-test",
  "path:/api/ee/action-test",
  "path:/api/ee/measure-test",
  "path:/api/ee/data-test-run",
];

function getCallCount(route: string) {
  return fetchMock.callHistory.calls(route).length;
}

const MEMBERS = [
  { ...PAID_ORDERS_TEST, position: 0 },
  { ...REFUNDS_TEST, position: 1 },
  createMockUnavailableTestSuiteMember({
    test_entity_id: "hidden-test",
    status: "unreadable",
    position: 2,
  }),
];

const LAST_RUN = createMockTestSuiteRun({
  id: 7,
  status: "failed",
  members: [
    createMockTestSuiteRunStoredMember({
      test_entity_id: PAID_ORDERS_TEST.test_entity_id,
      status: "passed",
      data_test_run_id: 70,
    }),
    createMockTestSuiteRunStoredMember({
      test_entity_id: REFUNDS_TEST.test_entity_id,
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
  return getCell(screen.getByRole("row", { name: testName }), "Last result");
}

describe("TestSuiteOverviewPage", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("names and links the tests from the suite without listing every test", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    await waitFor(() =>
      expect(
        screen.getByRole("link", { name: /Keeps only paid orders/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataTestRun(
          Urls.transformTest(
            PAID_ORDERS_TRANSFORM_ID,
            PAID_ORDERS_TEST.test_id,
          ),
          70,
        ),
      ),
    );
    await waitFor(() =>
      expect(
        getCell(
          screen.getByRole("row", { name: /Keeps only paid orders/ }),
          "What it tests",
        ),
      ).toHaveTextContent("Paid orders"),
    );
    DATA_TEST_LIST_PATHS.forEach((path) => expect(getCallCount(path)).toBe(0));
  });

  it("links a metric test to its page with the metric from the suite", async () => {
    setup({
      suite: {
        ...SUITE,
        last_run: null,
        members: [
          createMockTestSuiteMember({
            test_type: "card",
            test_entity_id: "active-customers-test",
            test_id: 3,
            name: "Counts active customers",
            subject_id: 20,
          }),
        ],
      },
    });
    setupCardEndpoints(createMockCard({ id: 20, name: "Active customers" }));

    expect(
      await screen.findByRole("link", { name: /Counts active customers/ }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTest(20, 3));
    expect(await screen.findByText("Active customers")).toBeInTheDocument();
  });

  it("shows the suite's entity id and each test's entity id", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    expect(
      await screen.findByRole("button", {
        name: `Copy entity ID ${SUITE.entity_id}`,
      }),
    ).toBeInTheDocument();
    expect(
      getCell(
        screen.getByRole("row", { name: /Keeps only paid orders/ }),
        "Entity ID",
      ),
    ).toHaveTextContent(PAID_ORDERS_TEST.test_entity_id);
    expect(
      getCell(
        screen.getByRole("row", { name: /A test you can't see/ }),
        "Entity ID",
      ),
    ).toHaveTextContent("hidden-test");
  });

  it("copies a test's entity id without opening the test", async () => {
    const user = userEvent.setup();
    setup({ suite: SUITE, lastRun: LAST_RUN });

    await user.click(
      await screen.findByRole("button", {
        name: `Copy entity ID ${PAID_ORDERS_TEST.test_entity_id}`,
      }),
    );

    expect(await navigator.clipboard.readText()).toBe(
      PAID_ORDERS_TEST.test_entity_id,
    );
    expect(screen.queryByText("Other page")).not.toBeInTheDocument();
    expect(screen.getByTestId("test-suite-overview")).toBeInTheDocument();
  });

  it("copies a test's entity id with the keyboard without opening the test", async () => {
    const user = userEvent.setup();
    setup({ suite: SUITE, lastRun: LAST_RUN });
    const copyButton = await screen.findByRole("button", {
      name: `Copy entity ID ${REFUNDS_TEST.test_entity_id}`,
    });

    act(() => copyButton.focus());
    await user.keyboard("{Enter}");

    expect(await navigator.clipboard.readText()).toBe(
      REFUNDS_TEST.test_entity_id,
    );
    expect(screen.queryByText("Other page")).not.toBeInTheDocument();
    expect(screen.getByTestId("test-suite-overview")).toBeInTheDocument();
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

  it("links back to the Suites tab of Tests", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    expect(await screen.findByRole("link", { name: "Tests" })).toHaveAttribute(
      "href",
      Urls.dataStudioTestSuites(),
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
    await waitFor(() =>
      expect(getResultCell(/Keeps only paid orders/)).toHaveTextContent(
        "Passed",
      ),
    );
    expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
      "Failed",
    );
    expect(getResultCell(/A test you can't see/)).toHaveTextContent("—");
  });

  it("links a test to its run from the last suite run", async () => {
    setup({ suite: SUITE, lastRun: LAST_RUN });

    await waitFor(() =>
      expect(
        screen.getByRole("link", { name: /Counts refunds as revenue/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataTestRun(
          Urls.transformTest(PAID_ORDERS_TRANSFORM_ID, REFUNDS_TEST.test_id),
          71,
        ),
      ),
    );
  });

  describe("measure tests", () => {
    const MEASURE = createMockMeasure({
      id: 30,
      table_id: 40,
      name: "Gross revenue",
    });
    const MEASURE_TEST = createMockTestSuiteMember({
      test_type: "measure",
      test_entity_id: "gross-revenue-test",
      test_id: 5,
      name: "Sums gross revenue",
      subject_id: MEASURE.id,
      table: { id: MEASURE.table_id, db_id: 2, schema: "PUBLIC" },
    });
    const MEASURE_SUITE = createMockTestSuite({
      id: 1,
      last_run: null,
      members: [MEASURE_TEST],
    });

    afterEach(() => {
      reinitialize();
    });

    it("links a measure test to its Library page and names its measure", async () => {
      setup({
        suite: MEASURE_SUITE,
        measures: [MEASURE],
        hasLibrary: true,
      });

      expect(
        await screen.findByRole("link", { name: /Sums gross revenue/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataTest(
          Urls.dataStudioPublishedTableMeasure(MEASURE.table_id, MEASURE.id),
          MEASURE_TEST.test_id,
        ),
      );
      expect(
        await screen.findByRole("row", { name: /Gross revenue/ }),
      ).toBeInTheDocument();
    });

    it("links a measure test to its Data model page without the Library", async () => {
      setup({ suite: MEASURE_SUITE, measures: [MEASURE] });

      expect(
        await screen.findByRole("link", { name: /Sums gross revenue/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataTest(
          Urls.dataStudioDataModelMeasure({
            databaseId: 2,
            schemaName: "PUBLIC",
            tableId: MEASURE.table_id,
            measureId: MEASURE.id,
          }),
          MEASURE_TEST.test_id,
        ),
      );
    });

    it("does not link a measure test whose table is gone", async () => {
      setup({
        suite: {
          ...MEASURE_SUITE,
          members: [{ ...MEASURE_TEST, table: null }],
        },
        measures: [MEASURE],
      });

      expect(
        await screen.findByRole("row", { name: /Sums gross revenue/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: /Sums gross revenue/ }),
      ).not.toBeInTheDocument();
    });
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
    setupGetTestSuiteRunEndpointError(LAST_RUN, 500, {
      message: "The run couldn't be loaded.",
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
        "Couldn't run the suite: You don't have permissions to do that.",
      ),
    ).toBeInTheDocument();
  });

  it("tracks the run even when the server refuses it", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    setupRunTestSuiteEndpointError(SUITE.id, 403, {
      message: "You don't have permissions to do that.",
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText(
        "Couldn't run the suite: You don't have permissions to do that.",
      ),
    ).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_trigger_manual_run",
      target_id: SUITE.id,
      triggered_from: "suite_overview",
    });
  });

  it("says the run couldn't be confirmed when the connection to the server is lost", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    fetchMock.post(`path:/api/ee/test-suite/${SUITE.id}/run`, {
      throws: new TypeError("Failed to fetch"),
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText(
        "The suite run couldn't be confirmed because the connection to the server was lost. The suite may still have run: check the suite's runs before you try again.",
      ),
    ).toBeInTheDocument();
  });

  it("shows the status when the server refuses the run without a message", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    setupRunTestSuiteEndpointError(SUITE.id, 502, "");

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(
      await screen.findByText(
        "The server returned an error (502), so the suite run couldn't be confirmed. Check the suite's runs before you try again.",
      ),
    ).toBeInTheDocument();
  });

  it("disables Run now for a suite with no tests", async () => {
    setup({ suite: { ...SUITE, last_run: null, members: [] } });

    expect(
      await screen.findByText("This suite has no tests"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Run now/ })).toBeDisabled();
  });

  it("shows a loading indicator while the suite loads", async () => {
    fetchMock.get(`path:/api/ee/test-suite/${SUITE.id}`, SUITE, {
      delay: 1000,
    });
    setup({ suite: SUITE, lastRun: LAST_RUN });
    await waitFor(() =>
      expect(getCallCount(`path:/api/ee/test-suite/${SUITE.id}`)).toBe(1),
    );
    await act(() => new Promise((resolve) => setTimeout(resolve, 100)));

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByRole("row")).not.toBeInTheDocument();

    expect(
      await screen.findByRole("row", { name: /Keeps only paid orders/ }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("keeps the tests and Run now while the first run's results load", async () => {
    setup({ suite: { ...SUITE, last_run: null } });
    await screen.findByRole("row", { name: /Counts refunds as revenue/ });
    const lastRunPath = `path:/api/ee/test-suite/${SUITE.id}/runs/${LAST_RUN.id}`;
    setupGetTestSuiteEndpoint(SUITE);
    fetchMock.get(lastRunPath, LAST_RUN, { delay: 1000 });
    setupRunTestSuiteEndpoint({
      id: LAST_RUN.id,
      suite_id: SUITE.id,
      status: "failed",
      members: [],
    });

    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));
    await waitFor(() => expect(getCallCount(lastRunPath)).toBe(1));

    expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent("—");
    expect(screen.getByTestId("run-button")).toBeInTheDocument();
    await waitFor(
      () =>
        expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
          "Failed",
        ),
      { timeout: 3000 },
    );
  });

  it("refreshes the suite's runs after Run now", async () => {
    const runsPath = `path:/api/ee/test-suite/${SUITE.id}/runs`;
    setupListTestSuiteRunsEndpoint(SUITE.id, []);
    setup({
      suite: { ...SUITE, last_run: null },
      otherContent: <SuiteRunsList suiteId={SUITE.id} />,
    });
    await screen.findByRole("row", { name: /Counts refunds as revenue/ });
    await waitFor(() => expect(getCallCount(runsPath)).toBe(1));
    setupRunTestSuiteEndpoint({
      id: 8,
      suite_id: SUITE.id,
      status: "passed",
      members: [],
    });

    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));

    await waitFor(() => expect(getCallCount(runsPath)).toBe(2));
  });

  it("refreshes the lists of tests and of test runs after Run now", async () => {
    DATA_TEST_TYPES.forEach((testType) =>
      setupListDataTestsEndpoint(testType, []),
    );
    setupListDataTestRunsEndpoint(createMockListDataTestRunsResponse());
    setup({
      suite: { ...SUITE, last_run: null },
      otherContent: <DataTestLists />,
    });
    await screen.findByRole("row", { name: /Counts refunds as revenue/ });
    await waitFor(() =>
      DATA_TEST_LIST_PATHS.forEach((path) =>
        expect(getCallCount(path)).toBe(1),
      ),
    );
    setupRunTestSuiteEndpoint({
      id: 8,
      suite_id: SUITE.id,
      status: "passed",
      members: [],
    });

    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));

    await waitFor(() =>
      DATA_TEST_LIST_PATHS.forEach((path) =>
        expect(getCallCount(path)).toBe(2),
      ),
    );
  });

  it("stops polling once the run in progress ends", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const suitePath = `path:/api/ee/test-suite/${SUITE.id}`;
    const lastRunPath = `path:/api/ee/test-suite/${SUITE.id}/runs/${LAST_RUN.id}`;
    setup({
      suite: {
        ...SUITE,
        last_run: createMockTestSuiteLastRun({
          id: LAST_RUN.id,
          status: "started",
        }),
      },
      lastRun: { ...LAST_RUN, status: "started", members: null },
    });
    expect(
      await screen.findByRole("button", { name: /Running now/ }),
    ).toBeDisabled();

    setupGetTestSuiteEndpoint(SUITE);
    setupGetTestSuiteRunEndpoint(LAST_RUN);
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));
    await waitFor(() =>
      expect(getResultCell(/Counts refunds as revenue/)).toHaveTextContent(
        "Failed",
      ),
    );
    const suiteCallCount = getCallCount(suitePath);
    const lastRunCallCount = getCallCount(lastRunPath);

    act(() => jest.advanceTimersByTime(POLLING_INTERVAL * 3));
    await act(() => Promise.resolve());

    expect(getCallCount(suitePath)).toBe(suiteCallCount);
    expect(getCallCount(lastRunPath)).toBe(lastRunCallCount);
  });
});
