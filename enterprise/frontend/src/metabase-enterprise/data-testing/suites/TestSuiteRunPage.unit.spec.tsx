import {
  setupGetTestSuiteEndpoint,
  setupGetTestSuiteRunEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestSuiteRun } from "metabase-types/api";
import {
  createMockTestSuite,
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
};

function setup({ run }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupSuiteTestCatalog();
  setupGetTestSuiteEndpoint(SUITE);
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
  it("lists each test's result and links it to the test's own run", async () => {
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
