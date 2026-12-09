import {
  setupGetTestSuiteEndpoint,
  setupListTestSuiteRunsEndpoint,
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
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
} from "metabase-types/api/mocks";

import { TestSuiteRunsPage } from "./TestSuiteRunsPage";

const SUITE = createMockTestSuite({
  id: 1,
  name: "Nightly smoke",
  members: [createMockTestSuiteMember()],
});

type SetupOpts = {
  runs: TestSuiteRun[];
};

function setup({ runs }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupGetTestSuiteEndpoint(SUITE);
  setupListTestSuiteRunsEndpoint(SUITE.id, runs);
  renderWithProviders(
    <Route
      path="/data-studio/test-suites/:suiteId/runs"
      element={<TestSuiteRunsPage />}
    />,
    { withRouter: true, initialRoute: Urls.dataStudioTestSuiteRuns(SUITE.id) },
  );
}

function getCell(row: HTMLElement, columnName: string) {
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent);
  return within(row).getAllByRole("gridcell")[headers.indexOf(columnName)];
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

    const [row] = (await screen.findAllByRole("row")).filter(
      (row) => within(row).queryAllByRole("gridcell").length > 0,
    );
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

    const [row] = (await screen.findAllByRole("row")).filter(
      (row) => within(row).queryAllByRole("gridcell").length > 0,
    );
    expect(getCell(row, "Status")).toHaveTextContent("Timeout");
    expect(getCell(row, "Tests passed")).toHaveTextContent("—");
  });

  it("says when the suite has no runs", async () => {
    setup({ runs: [] });

    expect(await screen.findByText("No runs yet")).toBeInTheDocument();
  });
});
