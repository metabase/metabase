import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupDataAppEndpoint,
  setupDataAppEndpointWithError,
  setupDatabasesEndpoints,
  setupDependencyGraphsEndpoint,
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
} from "__support__/server-mocks";
import type { MockResponse } from "__support__/server-mocks/types";
import { mockSettings } from "__support__/settings";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import { dataAppApi } from "metabase-enterprise/api";
import type { DataTestRunDetail } from "metabase-types/api";
import {
  createMockCard,
  createMockCardDependencyNode,
  createMockCardTest,
  createMockCollection,
  createMockCollectionItem,
  createMockDataApp,
  createMockDataTestRunDetail,
  createMockDatabase,
  createMockTokenFeatures,
  createMockTransformDependencyNode,
  createMockUser,
} from "metabase-types/api/mocks";

import { CardTestRunPage } from "./CardTestRunPage";

const RUN = createMockDataTestRunDetail({
  id: 7,
  test_type: "card",
  test_id: 2,
  status: "failed",
  result: {
    status: "failed",
    tables: {},
    expectations: [
      {
        name: "no refunds",
        type: "empty",
        status: "failed",
        columns: [{ name: "refund_id", database_type: "integer" }],
        sample: [{ refund_id: 31 }],
        truncated: 0,
      },
    ],
  },
});

const SLOW_RUN = createMockDataTestRunDetail({
  id: 9,
  test_type: "card",
  test_id: 2,
  status: "passed",
  result: { status: "passed", tables: {}, expectations: [] },
});
const SLOW_RESPONSE_DELAY = 500;

type SetupOpts = {
  run?: DataTestRunDetail;
  search?: string;
  isAdmin?: boolean;
  runResponse?: MockResponse<DataTestRunDetail>;
  runError?: { status: number; body: string };
};

function setup({
  run = RUN,
  runResponse = run,
  runError,
  search = "",
  isAdmin = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({ id: 1, native_permissions: "write" }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupCardEndpoints(
    createMockCard({ id: 1, type: "metric", name: "Revenue", database_id: 1 }),
  );
  setupGetDataTestEndpoint(
    "card",
    createMockCardTest({ id: 2, card_id: 1, name: "Refunds", last_run: RUN }),
  );
  if (runError !== undefined) {
    setupGetDataTestRunEndpointWithError(run.id, runError);
  } else {
    setupGetDataTestRunEndpoint(run, runResponse);
  }
  setupGetDataTestRunEndpoint(SLOW_RUN, SLOW_RUN, {
    delay: SLOW_RESPONSE_DELAY,
  });

  return renderWithProviders(
    <Route
      path="/data-studio/library/metrics/:cardId/tests/:testId/runs/:runId"
      element={<CardTestRunPage />}
    />,
    {
      withRouter: true,
      initialRoute:
        Urls.dataTestRun(Urls.dataStudioMetricTest(1, 2), run.id) + search,
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: isAdmin }),
      },
    },
  );
}

describe("CardTestRunPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("shows the stored result of a run of the card test", async () => {
    setup();

    const result = await screen.findByRole("region", { name: "Result" });
    const expectation = within(result).getByRole("group", {
      name: "no refunds",
    });
    expect(expectation).toHaveTextContent("Failed");
    expect(
      within(
        within(expectation).getByRole("row", { name: /Unexpected/ }),
      ).getByText("31"),
    ).toBeInTheDocument();
  });

  it("links back to the runs of the test and to the metric", async () => {
    setup();

    const breadcrumbs = within(
      await screen.findByTestId("card-test-header"),
    ).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Runs" }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTestRuns(1, 2));
    const page = screen.getByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Revenue" }),
    ).toHaveAttribute("href", Urls.dataStudioMetric(1));
  });

  it("shows the run in the title and links the breadcrumbs to the test and its runs", async () => {
    setup();

    const header = await screen.findByTestId("card-test-header");
    const breadcrumbs = within(header).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Refunds" }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTest(1, 2));
    expect(
      within(breadcrumbs).getByRole("link", { name: "Runs" }),
    ).toHaveAttribute("href", Urls.dataStudioMetricTestRuns(1, 2));
    expect(within(breadcrumbs).getByText(/^Run from /)).toBeInTheDocument();
    expect(within(header).getAllByText(/^Run from /)).toHaveLength(2);
  });

  it("shows no tabs on the run page", async () => {
    setup();

    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("card-test-header")).getAllByText(/Run from/),
    ).toHaveLength(2);
    expect(screen.queryAllByRole("tab")).toHaveLength(0);
  });

  it.each([
    { description: "another test", test_type: "card" as const, test_id: 3 },
    {
      description: "a test of another type",
      test_type: "transform" as const,
      test_id: 2,
    },
  ])(
    "shows no title or breadcrumb of a run of $description",
    async ({ test_type, test_id }) => {
      setup({
        run: createMockDataTestRunDetail({ id: 8, test_type, test_id }),
      });

      expect(await screen.findByText("Not found.")).toBeInTheDocument();
      expect(screen.queryAllByText(/Run from/)).toHaveLength(0);
    },
  );

  it("shows that the page is loading until the run has loaded", async () => {
    const response = defer<DataTestRunDetail>();
    setup({ runResponse: () => response.promise });

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(`path:/api/ee/data-test-run/${RUN.id}`),
      ).toHaveLength(1),
    );
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();

    response.resolve(RUN);
    expect(
      await screen.findByRole("region", { name: "Result" }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("shows a loading indicator, not the previous run, while another run of the test loads", async () => {
    const { router } = setup();
    expect(
      await screen.findByRole("group", { name: "no refunds" }),
    ).toBeInTheDocument();

    act(() => {
      router?.navigate(
        Urls.dataTestRun(Urls.dataStudioMetricTest(1, 2), SLOW_RUN.id),
      );
    });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByRole("group", { name: "no refunds" }),
    ).not.toBeInTheDocument();
  });

  it("shows the error when the run can't be loaded", async () => {
    setup({ runError: { status: 404, body: "No such run" } });

    expect(await screen.findByText("No such run")).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Result" }),
    ).not.toBeInTheDocument();
  });

  it("says so when a run has no stored result", async () => {
    setup({ run: { ...RUN, result: null } });

    const result = await screen.findByRole("region", { name: "Result" });
    expect(
      within(result).getByText("This run has no stored result."),
    ).toBeInTheDocument();
  });

  it("shows the error and not the run when a poll of a run in progress fails", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    setup({ run: { ...RUN, status: "started", result: null } });
    expect(
      await screen.findByText("This run is still in progress."),
    ).toBeInTheDocument();

    setupGetDataTestRunEndpointWithError(RUN.id, {
      status: 404,
      body: "No such run",
    });
    act(() => jest.advanceTimersByTime(POLLING_INTERVAL));

    expect(await screen.findByText("No such run")).toBeInTheDocument();
    expect(
      screen.queryByText("This run is still in progress."),
    ).not.toBeInTheDocument();
  });
});

describe("data app context on a failed card test run", () => {
  const app = createMockDataApp({ resource_collection_id: 42 });
  const search = `?dataApp=${app.slug}`;
  const link = { name: "Back to Sales tests" };
  const copy = { name: "Copy prompt to fix" };
  const fix = { name: "Fix in MB Code" };
  const collection = { id: app.resource_collection_id };

  beforeEach(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({
        "data-apps": true,
        "transforms-testing": true,
        dependencies: true,
      }),
    });
    setupEnterpriseOnlyPlugin("data-apps");
    setupEnterpriseOnlyPlugin("data-testing");
  });

  afterEach(() => {
    reinitialize();
  });

  function setupDirectDependency() {
    setupDataAppEndpoint(app);
    setupCollectionItemsEndpoint({
      collection,
      collectionItems: [
        createMockCollectionItem({ model: "metric", id: 1, name: "Revenue" }),
      ],
    });
    return setup({ search, isAdmin: true });
  }

  it("offers one prompt for both actions and clears them outside the app", async () => {
    const writeText = jest.mocked(navigator.clipboard.writeText).mockClear();
    const { router } = setupDirectDependency();
    expect(await screen.findByRole("link", link)).toHaveAttribute(
      "href",
      Urls.dataStudioDataAppTests(app.slug),
    );
    expect(writeText).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", copy));
    expect(writeText).toHaveBeenCalledTimes(1);
    const prompt = [
      'In the "Sales" data app, the test "Refunds" (test ID "card-test-1") failed for "Revenue".',
      'The expectation "no refunds" failed.',
      "Find and fix the cause without changing the test expectations. Rerun the test to verify the fix.",
    ].join("\n");
    expect(writeText).toHaveBeenCalledWith(prompt);
    expect(screen.getByRole("link", fix)).toHaveAttribute(
      "href",
      `mbcode://chat?prompt=${encodeURIComponent(prompt)}`,
    );
    expect(
      fetchMock.callHistory.calls("path:/api/ee/data-test-run/7"),
    ).toHaveLength(1);
    expect(fetchMock.callHistory.calls("path:/api/ee/card-test")).toHaveLength(
      0,
    );
    expect(
      fetchMock.callHistory.calls(/test-suite|dependencies\/graph/),
    ).toHaveLength(0);

    act(() =>
      router?.navigate(
        Urls.dataTestRun(Urls.dataStudioMetricTest(1, 2), RUN.id),
      ),
    );
    expect(screen.queryByRole("link", link)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", fix)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", copy)).not.toBeInTheDocument();
  });

  it("recognizes the current app’s readable upstream dependencies", async () => {
    setupEnterpriseOnlyPlugin("dependencies");
    setupDataAppEndpoint(app);
    setupCollectionItemsEndpoint({ collection, collectionItems: [] });
    setupDependencyGraphsEndpoint([
      {
        entity: { type: "data-app", id: app.id },
        graph: { nodes: [createMockCardDependencyNode({ id: 1 })], edges: [] },
      },
    ]);
    setup({ search, isAdmin: true });
    expect(await screen.findByRole("link", link)).toBeVisible();
    expect(screen.getByRole("link", fix)).toBeVisible();
    expect(screen.getByRole("button", copy)).toBeVisible();
  });

  it("keeps both links when clipboard support is unavailable", async () => {
    const clipboard = navigator.clipboard;
    try {
      Object.assign(navigator, { clipboard: undefined });
      setupDirectDependency();
      expect(await screen.findByRole("link", link)).toBeVisible();
      expect(screen.getByRole("link", fix)).toBeVisible();
      expect(screen.queryByRole("button", copy)).not.toBeInTheDocument();
    } finally {
      Object.assign(navigator, { clipboard });
    }
  });

  it("does not accept a dependency of a different type with the same ID", async () => {
    setupEnterpriseOnlyPlugin("dependencies");
    setupDataAppEndpoint(app);
    setupCollectionItemsEndpoint({ collection, collectionItems: [] });
    setupDependencyGraphsEndpoint([
      {
        entity: { type: "data-app", id: app.id },
        graph: {
          nodes: [createMockTransformDependencyNode({ id: 1 })],
          edges: [],
        },
      },
    ]);
    setup({ search, isAdmin: true });
    await waitFor(() =>
      expect(
        fetchMock.callHistory.called("path:/api/ee/dependencies/graph"),
      ).toBe(true),
    );
    await act(() => fetchMock.callHistory.flush(true));
    expect(screen.queryByRole("link", link)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", fix)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", copy)).not.toBeInTheDocument();
  });

  it("does not look up dependencies before revalidating a cached app", async () => {
    setupDataAppEndpointWithError(app.slug);
    setupCollectionItemsEndpoint({ collection, collectionItems: [] });
    const response = defer<DataTestRunDetail>();
    const { store } = setup({
      search,
      isAdmin: true,
      runResponse: () => response.promise,
    });
    await act(async () => {
      await store.dispatch(
        dataAppApi.util.upsertQueryData("getDataApp", app.slug, app),
      );
    });
    response.resolve(RUN);
    await waitFor(() =>
      expect(fetchMock.callHistory.called("path:/api/ee/apps/sales")).toBe(
        true,
      ),
    );
    await act(() => fetchMock.callHistory.flush(true));
    expect(
      fetchMock.callHistory.calls(/collection\/42|dependencies\/graph/),
    ).toHaveLength(0);
    expect(screen.queryByRole("link", link)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", fix)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", copy)).not.toBeInTheDocument();
  });

  it.each([
    { reason: "ordinary run visit", search: "" },
    { reason: "invalid app slug", search: "?dataApp=.." },
    { reason: "no admin access", isAdmin: false },
    { reason: "restricted result", run: { ...RUN, can_read_result: false } },
    { reason: "wrong run returned", runResponse: { ...RUN, id: 8 } },
    { reason: "disabled plugins", disabled: true },
  ])("skips all app lookups for $reason", async ({ disabled, ...options }) => {
    if (disabled) {
      reinitialize();
    }
    setup({ search, isAdmin: true, ...options });
    await screen.findByRole("region", { name: "Result" });
    expect(
      fetchMock.callHistory.calls(
        /ee\/apps\/|collection\/42|dependencies\/graph/,
      ),
    ).toHaveLength(0);
    expect(screen.queryByRole("link", link)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", fix)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", copy)).not.toBeInTheDocument();
  });
});
