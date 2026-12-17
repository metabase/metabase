import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetTestSuiteEndpoint,
  setupListTestSuiteRunsEndpoint,
  setupRunTestSuiteEndpoint,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import type {
  TestSuiteRun,
  TestSuiteRunMemberStatus,
} from "metabase-types/api";
import {
  createMockListTestSuiteRunsResponse,
  createMockTestSuite,
  createMockTestSuiteMember,
  createMockTestSuiteRun,
  createMockTestSuiteRunStoredMember,
} from "metabase-types/api/mocks";

import { PAGE_SIZE } from "../constants";

import { TestSuiteRunsPage } from "./TestSuiteRunsPage";
import { findDataRows, getCell, getDataRows } from "./test-utils";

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
  setupGetTestSuiteEndpoint(SUITE);
  setupListTestSuiteRunsEndpoint(SUITE.id, runs);
  return renderPage(initialRoute);
}

function renderPage(initialRoute = Urls.dataStudioTestSuiteRuns(SUITE.id)) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const { router } = renderWithProviders(
    <Route
      path="/data-studio/test-suites/:suiteId/runs"
      element={<TestSuiteRunsPage />}
    />,
    { withRouter: true, initialRoute },
  );
  return { router };
}

const RUNS_PATH = `path:/api/ee/test-suite/${SUITE.id}/runs`;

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

  it("counts only the tests that passed as passed", async () => {
    const statuses: TestSuiteRunMemberStatus[] = [
      "passed",
      "failed",
      "refused",
      "error",
      "forbidden",
      "missing",
    ];
    setup({
      runs: [
        createMockTestSuiteRun({
          status: "failed",
          members: statuses.map((status, position) =>
            createMockTestSuiteRunStoredMember({
              test_entity_id: `test-${position}`,
              position,
              status,
            }),
          ),
        }),
      ],
    });

    const [row] = await findDataRows();
    expect(getCell(row, "Tests passed")).toHaveTextContent("1 of 6");
  });

  it("sorts suite timestamps chronologically and keeps unfinished runs last", async () => {
    setup({
      runs: [
        createMockTestSuiteRun({
          id: 3,
          status: "started",
          start_time: "2026-04-01T21:00:12Z",
          end_time: null,
        }),
        createMockTestSuiteRun({
          id: 2,
          status: "failed",
          start_time: "2026-04-01T21:00:07Z",
          end_time: "2026-04-01T21:00:41Z",
        }),
        createMockTestSuiteRun({
          id: 1,
          status: "passed",
          start_time: "2025-12-16T21:00:07Z",
          end_time: "2025-12-16T21:00:41Z",
        }),
      ],
    });
    const rows = await findDataRows();
    expect(getCell(rows[1], "Started at")).toHaveTextContent(/:00:07/);
    expect(getCell(rows[1], "Ended at")).toHaveTextContent(/:00:41/);
    const header = screen.getByRole("columnheader", { name: /Ended at/ });
    const statuses = () =>
      getDataRows().map((row) => getCell(row, "Status").textContent);
    await userEvent.click(header);
    const first = statuses();
    await userEvent.click(header);
    const second = statuses();
    expect(first[2]).toBe("In progress");
    expect(second[2]).toBe("In progress");
    const ascending =
      header.getAttribute("aria-sort") === "ascending" ? second : first;
    expect(ascending.slice(0, 2)).toEqual(["Passed", "Failed"]);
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

  it("moves to the next page of runs", async () => {
    setupGetTestSuiteEndpoint(SUITE);
    fetchMock.get(RUNS_PATH, {
      ...createMockListTestSuiteRunsResponse([createMockTestSuiteRun()]),
      total: PAGE_SIZE + 1,
    });
    const { router } = renderPage();
    await findDataRows();

    await userEvent.click(screen.getByLabelText("Next page"));

    expect(router?.location.search).toBe("?page=1");
    await waitFor(() =>
      expect(
        fetchMock.callHistory.called(RUNS_PATH, {
          query: { offset: String(PAGE_SIZE), limit: String(PAGE_SIZE) },
        }),
      ).toBe(true),
    );
  });

  it("shows a loading indicator while the suite loads", async () => {
    fetchMock.get(`path:/api/ee/test-suite/${SUITE.id}`, SUITE, {
      delay: 100,
    });
    setupListTestSuiteRunsEndpoint(SUITE.id, []);
    renderPage();

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Run now/ }),
    ).not.toBeInTheDocument();
    expect(await screen.findByText("No runs yet")).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("shows the error when the suite can't be loaded", async () => {
    fetchMock.get(`path:/api/ee/test-suite/${SUITE.id}`, {
      status: 500,
      body: "The suite could not be loaded",
    });
    setupListTestSuiteRunsEndpoint(SUITE.id, []);
    renderPage();

    expect(
      await screen.findByText("The suite could not be loaded"),
    ).toBeInTheDocument();
  });

  it("shows a loading indicator while the runs load", async () => {
    setupGetTestSuiteEndpoint(SUITE);
    fetchMock.get(RUNS_PATH, createMockListTestSuiteRunsResponse([]), {
      delay: 100,
    });
    renderPage();

    expect(
      await screen.findByRole("button", { name: /Run now/ }),
    ).toBeInTheDocument();
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(await screen.findByText("No runs yet")).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("shows the error when the runs can't be loaded", async () => {
    setupGetTestSuiteEndpoint(SUITE);
    fetchMock.get(RUNS_PATH, {
      status: 500,
      body: "The runs could not be loaded",
    });
    renderPage();

    expect(
      await screen.findByText("The runs could not be loaded"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Run now/ })).toBeInTheDocument();
  });

  describe("polling", () => {
    afterEach(() => {
      jest.useRealTimers();
    });

    it("polls the runs while a run is in progress and stops once it ends", async () => {
      jest.useFakeTimers({ advanceTimers: true });
      let runs = [
        createMockTestSuiteRun({ id: 5, status: "started", members: null }),
      ];
      setupGetTestSuiteEndpoint(SUITE);
      fetchMock.get(RUNS_PATH, () => createMockListTestSuiteRunsResponse(runs));
      renderPage();
      const [row] = await findDataRows();
      expect(getCell(row, "Status")).toHaveTextContent("In progress");

      runs = [createMockTestSuiteRun({ id: 5, status: "passed" })];
      await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL));
      await waitFor(() =>
        expect(getCell(getDataRows()[0], "Status")).toHaveTextContent("Passed"),
      );

      const getRunsCallCount = () =>
        fetchMock.callHistory.calls(RUNS_PATH).length;
      const callCount = getRunsCallCount();
      await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL * 3));
      expect(getRunsCallCount()).toBe(callCount);
    });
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
