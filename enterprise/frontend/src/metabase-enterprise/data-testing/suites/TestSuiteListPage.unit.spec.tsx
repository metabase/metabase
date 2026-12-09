import userEvent from "@testing-library/user-event";

import { setupListTestSuitesEndpoint } from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestSuite } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteLastRun,
  createMockTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteListPage } from "./TestSuiteListPage";

type SetupOpts = {
  suites: TestSuite[];
};

function setup({ suites }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupListTestSuitesEndpoint(suites);
  renderWithProviders(
    <>
      <Route path="/data-studio/test-suites" element={<TestSuiteListPage />} />
      <Route
        path="/data-studio/test-suites/:suiteId"
        element={<div>Suite page</div>}
      />
    </>,
    { withRouter: true, initialRoute: Urls.dataStudioTestSuites() },
  );
}

const NIGHTLY = createMockTestSuite({
  id: 1,
  name: "Nightly smoke",
  members: [
    createMockTestSuiteMember({ test_entity_id: "a" }),
    createMockTestSuiteMember({ test_entity_id: "b" }),
  ],
  last_run: createMockTestSuiteLastRun({
    status: "failed",
    start_time: "2026-03-02T10:00:00Z",
  }),
});
const REVENUE = createMockTestSuite({
  id: 2,
  name: "Revenue pipeline",
  last_run: createMockTestSuiteLastRun({
    status: "passed",
    start_time: "2026-03-05T10:00:00Z",
  }),
});
const NEVER_RUN = createMockTestSuite({ id: 3, name: "Brand new" });

function getColumnValues(columnName: string) {
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent);
  const columnIndex = headers.indexOf(columnName);
  return screen
    .getAllByRole("row")
    .filter((row) => within(row).queryAllByRole("gridcell").length > 0)
    .map((row) => within(row).getAllByRole("gridcell")[columnIndex]);
}

describe("TestSuiteListPage", () => {
  it("shows each suite's test count, last run and its status", async () => {
    setup({ suites: [NIGHTLY, REVENUE, NEVER_RUN] });

    const row = await screen.findByRole("row", { name: /Nightly smoke/ });
    const cells = within(row).getAllByRole("gridcell");
    const headers = screen
      .getAllByRole("columnheader")
      .map((header) => header.textContent);
    expect(cells[headers.indexOf("Tests")]).toHaveTextContent("2");
    expect(cells[headers.indexOf("Last run")]).toHaveTextContent(
      "March 2, 2026",
    );
    expect(cells[headers.indexOf("Status")]).toHaveTextContent("Failed");
  });

  it("shows a placeholder for a suite that has never run", async () => {
    setup({ suites: [NEVER_RUN] });

    const row = await screen.findByRole("row", { name: /Brand new/ });
    const cells = within(row).getAllByRole("gridcell");
    const headers = screen
      .getAllByRole("columnheader")
      .map((header) => header.textContent);
    expect(cells[headers.indexOf("Status")]).toHaveTextContent("—");
  });

  it("sorts by the last run, newest first, with never-run suites last", async () => {
    setup({ suites: [NIGHTLY, NEVER_RUN, REVENUE] });
    await screen.findByRole("row", { name: /Nightly smoke/ });

    await userEvent.click(
      screen.getByRole("columnheader", { name: /Last run/ }),
    );

    expect(getColumnValues("Name").map((cell) => cell.textContent)).toEqual([
      "Revenue pipeline",
      "Nightly smoke",
      "Brand new",
    ]);
  });

  it("sorts by the last run's status", async () => {
    setup({ suites: [REVENUE, NEVER_RUN, NIGHTLY] });
    await screen.findByRole("row", { name: /Nightly smoke/ });

    await userEvent.click(screen.getByRole("columnheader", { name: /Status/ }));

    expect(getColumnValues("Name").map((cell) => cell.textContent)).toEqual([
      "Nightly smoke",
      "Revenue pipeline",
      "Brand new",
    ]);
  });

  it("opens a suite when its row is clicked", async () => {
    setup({ suites: [NIGHTLY] });

    await userEvent.click(
      await screen.findByRole("row", { name: /Nightly smoke/ }),
    );

    expect(await screen.findByText("Suite page")).toBeInTheDocument();
  });

  it("explains how to create a suite when there are none", async () => {
    setup({ suites: [] });

    expect(await screen.findByText("No test suites yet")).toBeInTheDocument();
  });
});
