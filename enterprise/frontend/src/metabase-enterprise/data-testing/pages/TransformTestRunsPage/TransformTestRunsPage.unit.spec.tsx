import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetTransformEndpoint,
  setupGetTransformTestEndpoint,
  setupListDataTestRunsEndpoint,
  setupRunTransformTestEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  ListDataTestRunsResponse,
  QueryTransformSource,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestRunUser,
  createMockDataTestRunWithUser,
  createMockDatabase,
  createMockListDataTestRunsResponse,
  createMockTransform,
  createMockTransformTest,
} from "metabase-types/api/mocks";

import { TransformTestRunsPage } from "./TransformTestRunsPage";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const QUERY_SOURCE: QueryTransformSource = {
  type: "query",
  query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
};

type SetupOpts = {
  response?: ListDataTestRunsResponse;
  initialRoute?: string;
};

function setup({
  response = createMockListDataTestRunsResponse(),
  initialRoute = Urls.transformTestRuns(1, 2),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({ id: 1, transforms_permissions: "write" }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupGetTransformEndpoint(
    createMockTransform({ id: 1, source: QUERY_SOURCE }),
  );
  setupGetTransformTestEndpoint(
    createMockTransformTest({ id: 2, transform_id: 1, name: "Refunds" }),
  );
  setupListDataTestRunsEndpoint(response);
  setupRunTransformTestEndpoint(2, {
    status: "passed",
    expectations: [],
    tables: {},
  });

  const { router } = renderWithProviders(
    <Route
      path="/data-studio/transforms/:transformId/tests/:testId/runs"
      element={<TransformTestRunsPage />}
    />,
    { withRouter: true, initialRoute },
  );
  return { router };
}

function getLastRunsRequestUrl() {
  const call = fetchMock.callHistory.lastCall("path:/api/ee/data-test-run", {
    method: "GET",
  });
  return new URL(call?.url ?? "", "http://localhost");
}

describe("TransformTestRunsPage", () => {
  afterEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("lists the runs with their status and who started them", async () => {
    setup({
      response: createMockListDataTestRunsResponse({
        data: [
          createMockDataTestRunWithUser({
            id: 1,
            status: "failed",
            initiated_by_user: createMockDataTestRunUser({
              common_name: "Ada Admin",
            }),
          }),
          createMockDataTestRunWithUser({
            id: 2,
            status: "passed",
            initiated_by_user: null,
          }),
        ],
        total: 2,
      }),
    });

    const failedRow = await screen.findByRole("row", { name: /Ada Admin/ });
    expect(within(failedRow).getByText("Failed")).toBeInTheDocument();
    expect(within(failedRow).getByText("2.0s")).toBeInTheDocument();
    expect(screen.getByRole("row", { name: /Passed/ })).toBeInTheDocument();
  });

  it("shows an empty state when the test has no runs", async () => {
    setup();

    expect(await screen.findByText("No runs yet")).toBeInTheDocument();
  });

  it("requests the page from the URL and moves to the next page", async () => {
    const { router } = setup({
      response: createMockListDataTestRunsResponse({
        data: [createMockDataTestRunWithUser()],
        total: 60,
        offset: 25,
      }),
      initialRoute: Urls.transformTestRuns(1, 2, { page: 1 }),
    });

    await screen.findByText("26 - 26");
    const url = getLastRunsRequestUrl();
    expect(url.searchParams.get("test-type")).toBe("transform");
    expect(url.searchParams.get("test-id")).toBe("2");
    expect(url.searchParams.get("offset")).toBe("25");

    await userEvent.click(screen.getByLabelText("Next page"));

    expect(router?.location.search).toBe("?page=2");
  });

  it("runs the test and shows the new run", async () => {
    const runs = [
      createMockDataTestRunWithUser({ id: 1, status: "passed" }),
      createMockDataTestRunWithUser({ id: 2, status: "passed" }),
    ];
    // Registered before `setup` so that these routes match first.
    fetchMock.get("path:/api/ee/data-test-run", ({ url }) => {
      const params = new URL(url).searchParams;
      const data =
        params.get("test-type") === "transform" && params.get("test-id") === "2"
          ? runs
          : [];
      return createMockListDataTestRunsResponse({
        data,
        total: data.length,
      });
    });
    fetchMock.post("path:/api/ee/transform-test/2/run", () => {
      runs.push(createMockDataTestRunWithUser({ id: 3, status: "passed" }));
      return { status: "passed", expectations: [], tables: {} };
    });
    setup();

    expect(await screen.findAllByRole("row", { name: /Passed/ })).toHaveLength(
      2,
    );
    await userEvent.click(screen.getByRole("button", { name: /Run now/ }));

    await waitFor(() => {
      expect(screen.getAllByRole("row", { name: /Passed/ })).toHaveLength(3);
    });
    expect(
      fetchMock.callHistory.called("path:/api/ee/transform-test/2/run", {
        method: "POST",
      }),
    ).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "transform_test_trigger_manual_run",
      target_id: 2,
      triggered_from: "test_runs",
    });
  });

  it("requests the runs matching the filters in the URL", async () => {
    setup({
      initialRoute: Urls.transformTestRuns(1, 2, {
        statuses: ["failed", "error"],
        startTime: "past7days",
      }),
    });

    await screen.findByText("No runs found");
    const url = getLastRunsRequestUrl();
    expect(url.searchParams.getAll("statuses")).toEqual(["failed", "error"]);
    expect(url.searchParams.get("start-time")).toBe("past7days");
  });

  it.each([
    ["Started at", "start-time"],
    ["Ended at", "end-time"],
  ])(
    "applies and clears %s while keeping the active status",
    async (label, parameter) => {
      const { router } = setup({
        initialRoute: Urls.transformTestRuns(1, 2, {
          statuses: ["failed"],
          page: 1,
        }),
      });
      await userEvent.click(await screen.findByLabelText(label));
      await userEvent.click(await screen.findByText("Previous 7 days"));
      await waitFor(() => {
        const params = getLastRunsRequestUrl().searchParams;
        expect(params.get(parameter)).toBe("past7days");
        expect(params.get("offset")).toBe("0");
        expect(params.getAll("statuses")).toEqual(["failed"]);
      });
      const activeFilter = screen.getByLabelText(label);
      expect(activeFilter).toHaveTextContent("Previous 7 days");
      await userEvent.click(
        screen.getByRole("button", { name: `Clear filter: ${label}` }),
      );
      expect(router?.location.search).toBe("?statuses=failed");
    },
  );

  it("filters by status and goes back to the first page", async () => {
    const { router } = setup({
      initialRoute: Urls.transformTestRuns(1, 2, { page: 1 }),
    });

    await userEvent.click(await screen.findByLabelText("Status"));
    await userEvent.click(await screen.findByLabelText("Failed"));
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    expect(router?.location.search).toBe("?statuses=failed");
  });

  it("says no runs were found when filters are set", async () => {
    setup({
      initialRoute: Urls.transformTestRuns(1, 2, { statuses: ["failed"] }),
    });

    expect(await screen.findByText("No runs found")).toBeInTheDocument();
  });

  it("opens the page of a run", async () => {
    const { router } = setup({
      response: createMockListDataTestRunsResponse({
        data: [
          createMockDataTestRunWithUser({
            id: 7,
            status: "failed",
            initiated_by_user: createMockDataTestRunUser({
              common_name: "Ada Admin",
            }),
          }),
        ],
        total: 1,
      }),
    });

    await userEvent.click(
      await screen.findByRole("row", { name: /Ada Admin/ }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/transforms/1/tests/2/runs/7",
      ),
    );
  });

  it("opens the page of a run from the keyboard, with one navigation", async () => {
    const { router } = setup({
      response: createMockListDataTestRunsResponse({
        data: [
          createMockDataTestRunWithUser({
            id: 7,
            initiated_by_user: createMockDataTestRunUser({
              common_name: "Ada Admin",
            }),
          }),
        ],
        total: 1,
      }),
    });
    await screen.findByRole("row", { name: /Ada Admin/ });
    const pathnames: string[] = [];
    router?.onLocationChange((location) => pathnames.push(location.pathname));

    screen.getByRole("treegrid", { name: "Test runs" }).focus();
    await userEvent.keyboard("{ArrowDown}{Enter}");

    await waitFor(() =>
      expect(pathnames).toEqual(["/data-studio/transforms/1/tests/2/runs/7"]),
    );
  });

  it("links a run to the URL of its page", async () => {
    setup({
      response: createMockListDataTestRunsResponse({
        data: [
          createMockDataTestRunWithUser({
            id: 7,
            initiated_by_user: createMockDataTestRunUser({
              common_name: "Ada Admin",
            }),
          }),
        ],
        total: 1,
      }),
    });

    expect(
      await screen.findByRole("link", { name: /Ada Admin/ }),
    ).toHaveAttribute("href", "/data-studio/transforms/1/tests/2/runs/7");
  });
});
