import {
  setupGetTestSuiteEndpoint,
  setupGetTestSuiteRunEndpoint,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type { TestSuite, TestSuiteRun } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
} from "metabase-types/api/mocks";

import { TestSuiteRunPage } from "./TestSuiteRunPage";
import {
  PAID_ORDERS_TEST,
  REFUNDS_TEST,
  setupSuiteTestCatalog,
} from "./test-utils";

const SUITE = createMockTestSuite({ id: 1, name: "Nightly smoke" });

type SetupOpts = {
  run: TestSuiteRun;
  suite?: TestSuite;
};

function setup({ run, suite = SUITE }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupSuiteTestCatalog();
  setupGetTestSuiteEndpoint(suite);
  setupGetTestSuiteRunEndpoint(run);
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

  it("lists each test's result and links it to its run, or to the test when it has none", async () => {
    setup({
      run: createMockTestSuiteRun({
        id: 9,
        suite_id: SUITE.id,
        status: "failed",
        members: [
          createMockTestSuiteRunStoredMember({
            test_entity_id: PAID_ORDERS_TEST.entity_id,
            status: "passed",
            data_test_run_id: 90,
          }),
          createMockTestSuiteRunStoredMember({
            test_entity_id: REFUNDS_TEST.entity_id,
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
    ).toHaveAttribute("href", Urls.transformTest(10, REFUNDS_TEST.id));
    expect(
      screen.getByRole("link", { name: /Keeps only paid orders/ }),
    ).toHaveAttribute(
      "href",
      Urls.dataTestRun(Urls.transformTest(10, PAID_ORDERS_TEST.id), 90),
    );
    expect(screen.getByRole("region", { name: "Info" })).toHaveTextContent(
      "Test User",
    );
  });

  it("names a test the reader can't read apart from a test that is gone or left the suite", async () => {
    setup({
      suite: {
        ...SUITE,
        members: [
          createMockTestSuiteMember({
            test_entity_id: "hidden-test",
            status: "unreadable",
            test_id: undefined,
            name: undefined,
            position: 0,
          }),
          createMockTestSuiteMember({
            test_entity_id: "deleted-test",
            status: "missing",
            test_id: undefined,
            name: undefined,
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
          test_entity_id: PAID_ORDERS_TEST.entity_id,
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
    setupSuiteTestCatalog();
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
});
