import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetTestSuiteEndpoint,
  setupListTestSuiteRunsEndpoint,
  setupRunTestSuiteEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestSuiteRun } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
} from "metabase-types/api/mocks";

import { PAGE_SIZE } from "../constants";

import { TestSuiteRunsPage } from "./TestSuiteRunsPage";
import { findDataRows, getCell } from "./test-utils";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

const SUITE = createMockTestSuite({
  id: 1,
  name: "Nightly smoke",
  members: [createMockTestSuiteMember()],
});

type SetupOpts = {
  runs: TestSuiteRun[];
  initialRoute?: string;
};

function setup({
  runs,
  initialRoute = Urls.dataStudioTestSuiteRuns(SUITE.id),
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupGetTestSuiteEndpoint(SUITE);
  setupListTestSuiteRunsEndpoint(SUITE.id, runs);
  renderWithProviders(
    <Route
      path="/data-studio/test-suites/:suiteId/runs"
      element={<TestSuiteRunsPage />}
    />,
    { withRouter: true, initialRoute },
  );
}

describe("TestSuiteRunsPage", () => {
  it("lists the runs with their status, passed tests and who ran them", async () => {
    setup({
      runs: [
        createMockTestSuiteRun({
          id: 5,
          status: "failed",
          members: [
            createMockTestSuiteRunStoredMember({ status: "passed" }),
            createMockTestSuiteRunStoredMember({
              test_entity_id: "other",
              status: "failed",
            }),
          ],
        }),
      ],
    });

    const [row] = await findDataRows();
    expect(getCell(row, "Status")).toHaveTextContent("Failed");
    expect(getCell(row, "Tests passed")).toHaveTextContent("1 of 2");
    expect(getCell(row, "Run by")).toHaveTextContent("Test User");
    expect(screen.getByRole("link", { name: /Failed/ })).toHaveAttribute(
      "href",
      Urls.dataStudioTestSuiteRun(SUITE.id, 5),
    );
  });

  it("shows a placeholder for a run that ended without results", async () => {
    setup({
      runs: [createMockTestSuiteRun({ status: "timeout", members: null })],
    });

    const [row] = await findDataRows();
    expect(getCell(row, "Status")).toHaveTextContent("Timeout");
    expect(getCell(row, "Tests passed")).toHaveTextContent("—");
  });

  it("loads the page of runs that the URL names", async () => {
    setup({
      runs: [createMockTestSuiteRun({ id: 5 })],
      initialRoute: Urls.dataStudioTestSuiteRuns(SUITE.id, { page: 2 }),
    });

    await findDataRows();
    expect(
      fetchMock.callHistory.called(`path:/api/ee/test-suite/${SUITE.id}/runs`, {
        query: { offset: String(2 * PAGE_SIZE), limit: String(PAGE_SIZE) },
      }),
    ).toBe(true);
  });

  it("says when the suite has no runs", async () => {
    setup({ runs: [] });

    expect(await screen.findByText("No runs yet")).toBeInTheDocument();
  });

  it("tracks a run started from the runs page", async () => {
    jest.mocked(trackSimpleEvent).mockClear();
    setup({ runs: [] });
    setupRunTestSuiteEndpoint({
      id: 8,
      suite_id: SUITE.id,
      status: "passed",
      members: [],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Run now/ }),
    );

    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_trigger_manual_run",
      target_id: SUITE.id,
      triggered_from: "suite_runs",
    });
  });
});
