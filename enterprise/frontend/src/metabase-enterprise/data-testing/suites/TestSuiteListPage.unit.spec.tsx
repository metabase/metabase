import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupListTestSuitesEndpoint } from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type { TestSuite } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteLastRun,
  createMockTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteListPage } from "./TestSuiteListPage";
import { getCell, getColumnCells } from "./test-utils";

type SetupOpts = {
  suites: TestSuite[];
};

function setup({ suites }: SetupOpts) {
  setupListTestSuitesEndpoint(suites);
  renderPage();
}

function renderPage() {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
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

describe("TestSuiteListPage", () => {
  it("shows each suite's test count, last run and its status", async () => {
    setup({ suites: [NIGHTLY, REVENUE, NEVER_RUN] });

    const row = await screen.findByRole("row", { name: /Nightly smoke/ });
    expect(getCell(row, "Tests")).toHaveTextContent("2");
    expect(getCell(row, "Last run")).toHaveTextContent("March 2, 2026");
    expect(getCell(row, "Status")).toHaveTextContent("Failed");
  });

  it("shows a placeholder for a suite that has never run", async () => {
    setup({ suites: [NEVER_RUN] });

    const row = await screen.findByRole("row", { name: /Brand new/ });
    expect(getCell(row, "Status")).toHaveTextContent("—");
  });

  it("sorts by the last run, newest first, with never-run suites last", async () => {
    setup({ suites: [NIGHTLY, NEVER_RUN, REVENUE] });
    await screen.findByRole("row", { name: /Nightly smoke/ });

    await userEvent.click(
      screen.getByRole("columnheader", { name: /Last run/ }),
    );

    expect(getColumnCells("Name").map((cell) => cell.textContent)).toEqual([
      "Revenue pipeline",
      "Nightly smoke",
      "Brand new",
    ]);
  });

  it("sorts by the last run's status", async () => {
    setup({ suites: [REVENUE, NEVER_RUN, NIGHTLY] });
    await screen.findByRole("row", { name: /Nightly smoke/ });

    await userEvent.click(screen.getByRole("columnheader", { name: /Status/ }));

    expect(getColumnCells("Name").map((cell) => cell.textContent)).toEqual([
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

  it("says when there are no suites", async () => {
    setup({ suites: [] });

    expect(await screen.findByText("No test suites yet")).toBeInTheDocument();
  });

  it("shows a loading indicator while the suites load", async () => {
    fetchMock.get("path:/api/ee/test-suite", [NIGHTLY], { delay: 100 });
    renderPage();

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      await screen.findByRole("row", { name: /Nightly smoke/ }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("shows the error when the suites can't be loaded", async () => {
    fetchMock.get("path:/api/ee/test-suite", {
      status: 500,
      body: "The suites could not be loaded",
    });
    renderPage();

    expect(
      await screen.findByText("The suites could not be loaded"),
    ).toBeInTheDocument();
  });

  describe("polling", () => {
    afterEach(() => {
      jest.useRealTimers();
    });

    it("polls the suites while a run is in progress and stops once it ends", async () => {
      jest.useFakeTimers({ advanceTimers: true });
      let suites: TestSuite[] = [
        {
          ...NIGHTLY,
          last_run: createMockTestSuiteLastRun({ status: "started" }),
        },
      ];
      fetchMock.get("path:/api/ee/test-suite", () => suites);
      renderPage();
      const row = await screen.findByRole("row", { name: /Nightly smoke/ });
      expect(getCell(row, "Status")).toHaveTextContent("In progress");

      suites = [NIGHTLY];
      await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL));
      await waitFor(() =>
        expect(
          getCell(screen.getByRole("row", { name: /Nightly smoke/ }), "Status"),
        ).toHaveTextContent("Failed"),
      );

      const getListCallCount = () =>
        fetchMock.callHistory.calls("path:/api/ee/test-suite").length;
      const callCount = getListCallCount();
      await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL * 3));
      expect(getListCallCount()).toBe(callCount);
    });
  });
});
