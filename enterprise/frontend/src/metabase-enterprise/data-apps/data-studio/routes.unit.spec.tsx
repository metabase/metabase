import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionEndpoints,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionItemsEndpointWithError,
  setupDataAppEndpoint,
  setupDataAppEndpointWithError,
  setupDataAppGroupsEndpoint,
  setupDataAppRepoStatusEndpoint,
  setupDatabaseListEndpoint,
  setupDependencyGraphsEndpoint,
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupListDataAppsEndpoint,
  setupListDataTestRunsEndpoint,
  setupListDataTestsEndpoint,
  setupListDataTestsEndpointError,
  setupRunDataTestEndpoint,
  setupRunDataTestEndpointError,
  setupTableQueryMetadataEndpoint,
  setupUserAcknowledgementEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { PLUGIN_DATA_TESTING, reinitialize } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { defer } from "metabase/utils/promise";
import type {
  CardTest,
  DataApp,
  RunCardTestResponse,
  TransformTest,
} from "metabase-types/api";
import {
  createMockActionTest,
  createMockCard,
  createMockCardDependencyNode,
  createMockCardTest,
  createMockCollection,
  createMockCollectionItem,
  createMockDataApp,
  createMockDataTestRun,
  createMockDataTestRunDetail,
  createMockDatabase,
  createMockDataset,
  createMockField,
  createMockImplicitQueryAction,
  createMockListDataTestRunsResponse,
  createMockTable,
  createMockTableDependencyNode,
  createMockTableDependencyNodeData,
  createMockTokenFeatures,
  createMockTransformDependencyNode,
  createMockTransformTest,
} from "metabase-types/api/mocks";

import { getDataStudioDataAppRoutes } from "./routes";

const SALES_APP = createMockDataApp({ id: 1, slug: "sales", name: "Sales" });

const TEAMS_APP = createMockDataApp({
  id: 2,
  slug: "teams",
  name: "Teams",
  enabled: true,
  resource_collection_id: 42,
});

const DATABASE = createMockDatabase({
  id: 1,
  name: "Writable",
  settings: { "database-enable-actions": true },
});

const TEAMS_TABLE = createMockTable({
  id: 10,
  db_id: DATABASE.id,
  db: DATABASE,
  display_name: "Scoreboard actions",
  fields: [
    createMockField({
      id: 100,
      table_id: 10,
      name: "ID",
      semantic_type: "type/PK",
    }),
  ],
});

const TEAM_LIST_CARD = createMockCard({ id: 12, name: "teamList" });

const ADD_TEAM_ACTION = createMockImplicitQueryAction({
  id: 22,
  name: "addTeam",
  model_id: null,
  table_id: TEAMS_TABLE.id,
  kind: "row/create",
});

function IsAdmin() {
  return <Outlet />;
}

type SetupOpts = {
  initialRoute: string;
};

function setup({ initialRoute }: SetupOpts) {
  setupDataAppGroupsEndpoint(TEAMS_APP.slug, []);
  setupDataAppRepoStatusEndpoint({ configured: false, url: null });

  return renderWithProviders(
    <Route path="/data-studio">
      {getDataStudioDataAppRoutes(IsAdmin)}
      <Route path="library/metrics">
        {PLUGIN_DATA_TESTING.getMetricTestRoutes()}
      </Route>
      <Route path="*" element={<div>Other page</div>} />
    </Route>,
    { withRouter: true, initialRoute },
  );
}

const getAboutSidebar = () => screen.getByTestId("data-app-about-sidebar");

describe("data app routes in Data Studio", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  it("opens an app from the list", async () => {
    setupListDataAppsEndpoint([SALES_APP, TEAMS_APP]);
    setupUserAcknowledgementEndpoints({
      key: "data-apps-build-guide",
      value: true,
    });
    setupDataAppEndpoint(TEAMS_APP);
    const { router } = setup({ initialRoute: "/data-studio/apps" });

    await userEvent.click(await screen.findByText("Teams"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/data-studio/apps/teams"),
    );
    expect(
      await screen.findByTestId("data-app-about-sidebar"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("data-app-header")).toHaveTextContent("Teams");
  });

  it("opens an app's question from the Questions tab", async () => {
    setupDataAppEndpoint(TEAMS_APP);
    setupCollectionItemsEndpoint({
      collection: { id: TEAMS_APP.resource_collection_id },
      collectionItems: [
        createMockCollectionItem({ id: 11, model: "card", name: "scoreList" }),
        createMockCollectionItem({ id: 12, model: "card", name: "teamList" }),
        createMockCollectionItem({
          id: ADD_TEAM_ACTION.id,
          model: "action",
          name: "addTeam",
        }),
      ],
    });
    setupCardEndpoints(TEAM_LIST_CARD);
    setupCardQueryEndpoints(TEAM_LIST_CARD, createMockDataset());
    const { router } = setup({ initialRoute: "/data-studio/apps/teams" });

    await userEvent.click(
      await screen.findByRole("tab", { name: "Questions" }),
    );
    expect(router?.location.pathname).toBe("/data-studio/apps/teams/questions");
    expect(await screen.findByText("scoreList")).toBeInTheDocument();
    expect(screen.queryByText("addTeam")).not.toBeInTheDocument();

    await userEvent.click(screen.getByText("teamList"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/apps/teams/questions/12",
      ),
    );
    expect(
      await screen.findByTestId("data-app-question-overview"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("data-studio-breadcrumbs")).toHaveTextContent(
      "teamList",
    );
  });

  describe("Tests tab", () => {
    const initialRoute = "/data-studio/apps/teams/tests";
    const failedTest = createMockCardTest({
      name: "Has an owner",
      can_run: false,
      last_run: createMockDataTestRun({
        id: 103,
        test_type: "card",
        status: "failed",
      }),
    });

    beforeEach(() => {
      setupDataAppEndpoint(TEAMS_APP);
      mockSettings({
        "token-features": createMockTokenFeatures({
          "transforms-testing": true,
          dependencies: true,
        }),
      });
      setupEnterpriseOnlyPlugin("data-testing");
      setupCollectionItemsEndpoint({
        collection: { id: TEAMS_APP.resource_collection_id },
        collectionItems: [
          createMockCollectionItem({ model: "card", id: 1, name: "Projects" }),
        ],
      });
    });

    afterEach(() => {
      reinitialize();
    });

    it("groups direct tests under their own app items and keeps the tab unbadged", async () => {
      setupCollectionItemsEndpoint({
        collection: { id: TEAMS_APP.resource_collection_id },
        collectionItems: [
          createMockCollectionItem({ model: "card", id: 1, name: "Projects" }),
          createMockCollectionItem({
            model: "action",
            id: 1,
            name: "Update project",
          }),
          createMockCollectionItem({ model: "card", id: 77, archived: true }),
        ],
      });
      setupListDataTestsEndpoint("card", [
        failedTest,
        failedTest,
        createMockCardTest({ id: 2, card_id: 77, name: "Archived" }),
        createMockCardTest({ id: 3, card_id: 88, name: "Unrelated" }),
      ]);
      setupListDataTestsEndpoint("action", [
        createMockActionTest({ name: "Saves the owner" }),
      ]);
      const { router } = setup({ initialRoute: "/data-studio/apps/teams" });
      await userEvent.click(await screen.findByRole("tab", { name: "Tests" }));
      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      expect(router?.location.pathname).toBe(initialRoute);
      expect(
        screen.getByRole("tab", { name: "Tests", selected: true }),
      ).toHaveTextContent(/^Tests$/);
      expect(tree.getByText("Has an owner")).toBeVisible();
      expect(tree.getAllByText("Failed")).toHaveLength(2);
      expect(tree.getByText("Saves the owner")).toBeVisible();
      expect(tree.queryByText("Archived")).not.toBeInTheDocument();
      expect(tree.queryByText("Unrelated")).not.toBeInTheDocument();
      await userEvent.click(tree.getByRole("button", { name: /Projects/ }));
      expect(tree.queryByText("Has an owner")).not.toBeInTheDocument();
      expect(tree.getByText("Saves the owner")).toBeVisible();
      expect(
        fetchMock.callHistory.calls(/test-suite|data-test-run/),
      ).toHaveLength(0);
    });

    it("shows visible tests on direct and upstream dependencies once, with no suite or run detail requests", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      const card = createMockCardDependencyNode({ id: 1 });
      const table = createMockTableDependencyNode({
        id: 1,
        data: createMockTableDependencyNodeData({
          display_name: "Source orders",
        }),
      });
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: {
            nodes: [
              card,
              createMockCardDependencyNode({ id: 2 }),
              createMockTransformDependencyNode({ id: 1 }),
              table,
              table,
            ],
            edges: [],
          },
        },
      ]);
      setupListDataTestsEndpoint("card", [
        failedTest,
        failedTest,
        createMockCardTest({ id: 3, card_id: 77, name: "Unrelated" }),
      ]);
      setupListDataTestsEndpoint("transform", [
        createMockTransformTest({ name: "No duplicates" }),
      ]);
      setup({ initialRoute });
      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      expect(tree.getByText("Has an owner")).toBeVisible();
      expect(tree.getByText("No duplicates")).toBeVisible();
      expect(
        screen.getByText("2 of 3 testable dependencies covered"),
      ).toBeVisible();
      expect(tree.getByText("Untested")).toBeVisible();
      expect(tree.getByText("Source orders")).toBeVisible();
      expect(tree.getByText("Unsupported")).toBeVisible();
      expect(tree.queryByText("Unrelated")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Run / }),
      ).not.toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls(/test-suite|data-test-run/),
      ).toHaveLength(0);
      await userEvent.click(screen.getByRole("tab", { name: "Direct" }));
      expect(tree.getByText("Has an owner")).toBeVisible();
      expect(tree.queryByText("No duplicates")).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("tab", { name: "Upstream" }));
      expect(tree.queryByText("Has an owner")).not.toBeInTheDocument();
      expect(tree.getByText("No duplicates")).toBeVisible();
      await userEvent.click(
        screen.getByRole("tab", { name: "All dependencies" }),
      );
      await userEvent.click(tree.getByRole("button", { name: /Projects/ }));
      expect(tree.queryByText("Has an owner")).not.toBeInTheDocument();
      await userEvent.click(tree.getByRole("button", { name: /Projects/ }));
      expect(tree.getByText("Failed")).toBeVisible();
    });

    it("keeps direct tests visible without complete coverage when the graph fails", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([]);
      setupListDataTestsEndpoint("card", [failedTest]);
      setup({ initialRoute });

      expect(
        await screen.findByText(/Couldn’t load upstream dependencies/),
      ).toBeVisible();
      expect(await screen.findByText("Has an owner")).toBeVisible();
      expect(screen.queryByText(/testable dependenc/)).not.toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: "Upstream" }),
      ).not.toBeInTheDocument();
    });

    it("does not count an unavailable catalog as an untested dependency", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: { nodes: [createMockTransformDependencyNode()], edges: [] },
        },
      ]);
      setupListDataTestsEndpoint("card", [failedTest]);
      setupListDataTestsEndpointError("transform", "Private failure");
      setup({ initialRoute });

      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      expect(tree.getByText("Unavailable")).toBeVisible();
      expect(tree.getByText("Has an owner")).toBeVisible();
      expect(tree.queryByText("Untested")).not.toBeInTheDocument();
      expect(tree.queryByText("0 tests")).not.toBeInTheDocument();
      expect(screen.queryByText(/testable dependenc/)).not.toBeInTheDocument();
      expect(screen.queryByText("Private failure")).not.toBeInTheDocument();
    });

    it("withholds a last run from a different test", async () => {
      setupListDataTestsEndpoint("card", [
        createMockCardTest({
          name: "Unique projects",
          last_run: createMockDataTestRun({
            test_type: "card",
            test_id: 99,
            status: "failed",
          }),
        }),
      ]);
      setup({ initialRoute });
      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      expect(tree.getByText("Unique projects")).toBeVisible();
      expect(
        screen.queryByRole("button", { name: /Run / }),
      ).not.toBeInTheDocument();
      expect(tree.queryByText("Failed")).not.toBeInTheDocument();
      expect(tree.getAllByText("No result").length).toBeGreaterThan(0);
      expect(fetchMock.callHistory.called("path:/api/ee/action-test")).toBe(
        false,
      );
    });

    it("summarizes latest results per unique test and separates dependency coverage from pass rate", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: {
            nodes: [
              createMockTableDependencyNode(),
              createMockTransformDependencyNode(),
            ],
            edges: [],
          },
        },
      ]);
      const passed = createMockCardTest({
        name: "Valid amounts",
        last_run: createMockDataTestRun({
          test_type: "card",
          id: 104,
          start_time: "2026-02-01T00:00:07Z",
          end_time: "2026-02-01T00:00:07.079Z",
        }),
      });
      setupListDataTestsEndpoint("card", [
        passed,
        passed,
        createMockCardTest({
          name: "Dates",
          id: 2,
          last_run: createMockDataTestRun({
            id: 105,
            test_type: "card",
            test_id: 2,
            start_time: "2026-02-01T00:00:41Z",
            end_time: "2026-02-01T00:00:42.500Z",
          }),
        }),
      ]);
      setupListDataTestsEndpoint("transform", []);
      setup({ initialRoute });
      const summary = within(
        await screen.findByRole("group", { name: "Latest test results" }),
      );
      expect(summary.getByRole("status")).toHaveTextContent("All tests passed");
      expect(summary.getByText("Latest per test · 2 runs")).toBeVisible();
      expect(summary.getByText("2 of 2 passed")).toBeVisible();
      expect(summary.getByText("100%")).toBeVisible();
      const tree = within(screen.getByRole("region", { name: "Test results" }));
      expect(tree.getByText(/:\d\d:07 [AP]M$/)).toBeVisible();
      const latest = tree.getByText(/:\d\d:41 [AP]M$/);
      expect(tree.getByText("79ms")).toBeVisible();
      expect(tree.getByText("1.5s")).toBeVisible();
      expect(
        summary.getByText(`Most recent run started ${latest.textContent}`),
      ).toHaveAttribute("datetime", "2026-02-01T00:00:41Z");
      expect(
        summary.getByText("1 of 2 testable dependencies covered"),
      ).toBeVisible();
      expect(screen.getAllByText("2/2 passed")).toHaveLength(2);
      expect(screen.getByText("Untested")).toBeVisible();
      expect(screen.getByText("Unsupported")).toBeVisible();
    });

    it("keeps filtered-out failures in the overall result and group totals", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: {
            nodes: [createMockTableDependencyNode()],
            edges: [],
          },
        },
      ]);
      setupListDataTestsEndpoint("card", [
        { ...failedTest, can_run: true },
        createMockCardTest({
          name: "Totals",
          id: 2,
          last_run: createMockDataTestRun({
            id: 104,
            test_type: "card",
            test_id: 2,
          }),
        }),
      ]);
      setup({ initialRoute });
      const summary = within(
        await screen.findByRole("group", { name: "Latest test results" }),
      );
      expect(summary.getByText("1 of 2 passed")).toBeVisible();
      expect(summary.getByText("50%")).toBeVisible();
      expect(
        screen.getByRole("button", { name: "Run 2 tests" }),
      ).toHaveAttribute("data-size", "md");
      expect(screen.getByRole("link", { name: "Failed" })).toHaveAttribute(
        "href",
        `${Urls.dataTestRun(Urls.dataStudioMetricTest(1, 1), 103)}?dataApp=teams`,
      );
      const filter = screen.getByRole("button", { name: "Filter" });
      expect(filter).toHaveAttribute("data-size", "md");
      await userEvent.click(filter);
      await userEvent.click(
        await screen.findByRole("checkbox", { name: "Passed (1)" }),
      );
      await userEvent.keyboard("{Escape}");
      expect(screen.queryByText("Has an owner")).not.toBeInTheDocument();
      expect(screen.getByText("Totals")).toBeVisible();
      expect(
        screen.getByRole("button", { name: "Run 1 test in Projects" }),
      ).toBeVisible();
      await userEvent.click(screen.getByRole("button", { name: "Filter (1)" }));
      await userEvent.click(
        screen.getByRole("checkbox", { name: "Failed (1)" }),
      );
      expect(screen.getByText("Has an owner")).toBeVisible();
      expect(screen.getByText("Totals")).toBeVisible();
      await userEvent.click(
        screen.getByRole("button", { name: "Clear filters" }),
      );
      expect(
        screen.getByRole("checkbox", { name: "Passed (1)" }),
      ).not.toBeChecked();
      await userEvent.click(
        screen.getByRole("checkbox", { name: "Passed (1)" }),
      );
      await userEvent.keyboard("{Escape}");

      expect(
        summary.getByText("Totals include all dependencies"),
      ).toBeVisible();
      expect(screen.getAllByText("1/2 passed")).toHaveLength(2);
      expect(summary.getByRole("status")).toHaveTextContent("1 test failed");
      expect(
        screen.getByRole("button", { name: /Projects.*1 test failed/ }),
      ).toBeVisible();
      await userEvent.click(screen.getByRole("tab", { name: "Upstream" }));
      expect(screen.queryByText("Totals")).not.toBeInTheDocument();
      expect(screen.getByText("Unsupported")).toBeVisible();
      expect(screen.getByRole("button", { name: "Filter" })).toBeVisible();
      expect(summary.getByRole("status")).toHaveTextContent("1 test failed");
      expect(summary.getByText("50%")).toBeVisible();
    });

    it.each([
      [403, "You don’t have permission to view this app’s tests."],
      [404, "This app couldn’t be found."],
    ] as const)(
      "stops before loading dependencies on app error %i",
      async (status, message) => {
        setupDataAppEndpointWithError("missing", { status });
        setup({ initialRoute: Urls.dataStudioDataAppTests("missing") });

        expect(await screen.findByRole("alert")).toHaveTextContent(message);
        expect(
          screen.queryByRole("button", { name: "Retry" }),
        ).not.toBeInTheDocument();
        expect(
          fetchMock.callHistory.calls(/\/items|dependencies\/graph|-test\b/),
        ).toHaveLength(0);
      },
    );

    it("waits for the catalog before distinguishing tests that have never run from untested dependencies", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: { nodes: [], edges: [] },
        },
      ]);
      const catalog = defer<CardTest[]>();
      setupListDataTestsEndpoint("card", () => catalog.promise);
      setup({ initialRoute });
      try {
        expect(await screen.findByText("Loading tests…")).toBeVisible();
        expect(
          screen.queryByText("No dependencies found"),
        ).not.toBeInTheDocument();
        expect(screen.queryByText("Untested")).not.toBeInTheDocument();
        expect(screen.queryByText("Unavailable")).not.toBeInTheDocument();
      } finally {
        catalog.resolve([
          createMockCardTest({ name: "Totals", last_run: null }),
        ]);
      }

      const summary = within(
        await screen.findByRole("group", { name: "Latest test results" }),
      );
      expect(summary.getByRole("status")).toHaveTextContent("No results yet");
      const tree = within(screen.getByRole("region", { name: "Test results" }));
      expect(tree.getByRole("link", { name: "Totals" })).toBeVisible();
      expect(tree.queryByText("Untested")).not.toBeInTheDocument();
      expect(
        tree.queryByRole("link", { name: "No result" }),
      ).not.toBeInTheDocument();
    });

    it("keeps the selected scope and readable tests visible while retrying only the failed catalog", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: {
            nodes: [createMockTransformDependencyNode({ id: 1 })],
            edges: [],
          },
        },
      ]);
      setupListDataTestsEndpoint("card", [
        createMockCardTest({
          name: "Totals",
          last_run: createMockDataTestRun({
            test_type: "card",
            status: "passed",
          }),
        }),
      ]);
      const catalog = defer<TransformTest[]>();
      setupListDataTestsEndpointError("transform", "Internal error", {
        repeat: 1,
      });
      setupListDataTestsEndpoint("transform", () => catalog.promise);
      setup({ initialRoute });
      const direct = await screen.findByRole("tab", { name: "Direct" });
      await userEvent.click(direct);
      try {
        await userEvent.click(screen.getByRole("button", { name: "Retry" }));
        await waitFor(() =>
          expect(
            fetchMock.callHistory.calls("path:/api/ee/transform-test"),
          ).toHaveLength(2),
        );
        expect(screen.getByRole("link", { name: "Totals" })).toBeVisible();
        await waitFor(() =>
          expect(screen.getByRole("button", { name: "Retry" })).toBeDisabled(),
        );
        expect(screen.queryByText("100%")).not.toBeInTheDocument();
      } finally {
        catalog.resolve([
          createMockTransformTest({
            name: "Unique projects",
            last_run: createMockDataTestRun({
              id: 104,
              test_type: "transform",
              status: "passed",
            }),
          }),
        ]);
      }

      expect(await screen.findByText("100%")).toBeVisible();
      expect(screen.getByRole("tab", { name: "Direct" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.queryByText("Unique projects")).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("tab", { name: "Upstream" }));
      expect(
        screen.getByRole("link", { name: "Unique projects" }),
      ).toHaveAttribute("href", Urls.transformTest(1, 1));
      expect(screen.getByRole("link", { name: "Passed" })).toHaveAttribute(
        "href",
        Urls.dataTestRun(Urls.transformTest(1, 1), 104),
      );
      expect(
        fetchMock.callHistory.calls("path:/api/ee/card-test"),
      ).toHaveLength(1);
      expect(fetchMock.callHistory.calls("dependency-graph")).toHaveLength(1);
    });

    it("shows the readable upstream scope when the app collection is unavailable", async () => {
      const app = createMockDataApp({
        slug: "new-app",
        resource_collection_id: 43,
      });
      setupDataAppEndpoint(app);
      setupCollectionItemsEndpointWithError({ collectionId: 43 });
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: app.id },
          graph: {
            nodes: [createMockTransformDependencyNode({ id: 1 })],
            edges: [],
          },
        },
      ]);
      setupListDataTestsEndpoint("transform", [
        createMockTransformTest({ name: "Unique projects" }),
      ]);
      setup({ initialRoute: Urls.dataStudioDataAppTests(app.slug) });

      expect(
        await screen.findByRole("link", { name: "Unique projects" }),
      ).toBeVisible();
      expect(screen.getByRole("alert")).toHaveTextContent(
        "Couldn’t load the app’s collection.",
      );
      expect(
        screen.queryByText("No dependencies found"),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Retry" })).toBeEnabled();
    });

    it("distinguishes untested from unavailable when a catalog fails and still shows readable results", async () => {
      setupCollectionItemsEndpoint({
        collection: { id: TEAMS_APP.resource_collection_id },
        collectionItems: [
          createMockCollectionItem({ model: "card", id: 1, name: "Projects" }),
          createMockCollectionItem({
            model: "dataset",
            id: 2,
            name: "Sales model",
          }),
          createMockCollectionItem({
            model: "action",
            id: 1,
            name: "Save project",
          }),
        ],
      });
      setupListDataTestsEndpoint("card", [failedTest]);
      setupListDataTestsEndpointError("action", "Private failure");
      setup({ initialRoute });
      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      expect(tree.getByText("Sales model")).toBeVisible();
      expect(tree.getByText("Untested")).toBeVisible();
      expect(tree.getByText("Save project")).toBeVisible();
      expect(tree.getByText("Unavailable")).toBeVisible();
      expect(tree.getByText("Has an owner")).toBeVisible();
      expect(screen.queryByText("Private failure")).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Retry" })).toBeVisible();
    });

    it("does not report zero tests or an untested dependency while the catalog is unavailable", async () => {
      setupListDataTestsEndpointError("card", "Internal error");
      setup({ initialRoute });
      expect(
        await screen.findByText("Some tests are unavailable."),
      ).toBeVisible();
      expect(screen.queryByText("0 tests")).not.toBeInTheDocument();
      expect(screen.queryByText("Untested")).not.toBeInTheDocument();
      expect(screen.queryByText("Passed")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Run / }),
      ).not.toBeInTheDocument();
      expect(screen.getByText("Projects")).toBeVisible();
    });

    it("clears the previous app’s test links when switching to an app without dependencies", async () => {
      setupListDataTestsEndpoint("card", [failedTest]);
      const next = createMockDataApp({
        id: 3,
        slug: "new-app",
        name: "Next app",
        resource_collection_id: 43,
      });
      setupDataAppEndpoint(next);
      setupCollectionItemsEndpoint({
        collection: { id: 43 },
        collectionItems: [],
      });
      const { router } = setup({ initialRoute });
      expect(await screen.findByRole("link", { name: "Failed" })).toBeVisible();
      act(() => router?.navigate(Urls.dataStudioDataAppTests(next.slug)));
      expect(await screen.findByText("No dependencies found")).toBeVisible();
      expect(screen.queryByText("Has an owner")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "Failed" }),
      ).not.toBeInTheDocument();
    });

    it("retries loading the app and keeps direct tests visible if the graph fails", async () => {
      const app = createMockDataApp({
        slug: "new-app",
        resource_collection_id: TEAMS_APP.resource_collection_id,
      });
      setupDataAppEndpointWithError(app.slug, { repeat: 1 });
      setupDataAppEndpoint(app);
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([]);
      setupListDataTestsEndpoint("card", [failedTest]);
      setup({ initialRoute: Urls.dataStudioDataAppTests(app.slug) });
      await userEvent.click(
        await screen.findByRole("button", { name: "Retry" }),
      );
      expect(await screen.findByText("Has an owner")).toBeVisible();
      expect(
        screen.getByText(/Couldn’t load upstream dependencies/),
      ).toBeVisible();
    });

    it("withholds the pass rate when the dependency graph is unavailable", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([]);
      setupListDataTestsEndpoint("card", [
        createMockCardTest({
          last_run: createMockDataTestRun({ test_type: "card" }),
        }),
      ]);
      setup({ initialRoute });
      const summary = within(
        await screen.findByRole("group", { name: "Latest test results" }),
      );
      expect(summary.getByRole("status")).toHaveTextContent(
        "Results incomplete",
      );
      expect(summary.queryByText("100%")).not.toBeInTheDocument();
      expect(summary.getByText("1 of 1 visible test passed")).toBeVisible();
      expect(
        screen.getByRole("button", { name: /Direct dependencies.*Partial/ }),
      ).toBeVisible();
      expect(
        screen.getByRole("button", { name: /Projects.*1\/1 passed/ }),
      ).toBeVisible();
    });

    it("hides the previous failure until the new result has loaded", async () => {
      setupEnterpriseOnlyPlugin("dependencies");
      setupDependencyGraphsEndpoint([
        {
          entity: { type: "data-app", id: TEAMS_APP.id },
          graph: { nodes: [], edges: [] },
        },
      ]);
      const finished = defer<RunCardTestResponse>();
      const refreshed = defer<CardTest[]>();
      const test = { ...failedTest, can_run: true };
      fetchMock.getOnce("path:/api/ee/card-test", [test]);
      fetchMock.get("path:/api/ee/card-test", () => refreshed.promise);
      fetchMock.post("path:/api/ee/card-test/1/run", () => finished.promise);
      setup({ initialRoute });
      const tree = within(
        await screen.findByRole("region", { name: "Test results" }),
      );
      const tab = screen.getByRole("tab", { name: "Tests" });
      expect(tab).toHaveTextContent(/^Tests$/);
      expect(tab).not.toHaveAccessibleDescription();
      expect(
        tree.getByRole("link", { name: "Failed" }),
      ).toHaveAccessibleDescription("Has an owner");
      await userEvent.click(
        screen.getByRole("button", { name: "Run test Has an owner" }),
      );
      expect(tree.getByText("Running…")).toBeVisible();
      expect(tab).not.toHaveAccessibleDescription();
      expect(screen.queryByText(/Most recent run/)).not.toBeInTheDocument();
      expect(
        tree.queryByRole("link", { name: "Failed" }),
      ).not.toBeInTheDocument();
      finished.resolve({ status: "passed", tables: {}, expectations: [] });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls("path:/api/ee/card-test"),
        ).toHaveLength(2),
      );
      expect(tree.getByText("Running…")).toBeVisible();
      refreshed.resolve([
        {
          ...test,
          last_run: createMockDataTestRun({ id: 104, test_type: "card" }),
        },
      ]);
      expect(await tree.findByRole("link", { name: "Passed" })).toHaveAttribute(
        "href",
        Urls.dataTestRun(Urls.dataStudioMetricTest(1, 1), 104),
      );
      expect(screen.getByRole("button", { name: "Run 1 test" })).toBeEnabled();
      expect(tab).toHaveTextContent(/^Tests$/);
      expect(fetchMock.callHistory.calls(/test-suite/)).toHaveLength(0);
    });

    it("runs only the tests in the chosen dependency and refreshes the saved results", async () => {
      setupCollectionItemsEndpoint({
        collection: { id: TEAMS_APP.resource_collection_id },
        collectionItems: [
          createMockCollectionItem({ model: "card", id: 1, name: "Projects" }),
          createMockCollectionItem({ model: "card", id: 2, name: "Users" }),
        ],
      });
      const first = createMockCardTest({ name: "Project totals" });
      const tests = [
        first,
        createMockCardTest({ name: "Unique names", id: 2 }),
        createMockCardTest({ name: "Active users", id: 3, card_id: 2 }),
        createMockCardTest({ name: "Restricted", id: 4, can_run: false }),
        createMockCardTest({
          name: "Refused",
          id: 5,
          database_refusal: {
            message: "Unavailable",
            error_code: "unavailable",
            database_id: 1,
          },
        }),
      ];
      setupListDataTestsEndpoint("card", tests);
      for (const id of [1, 2]) {
        setupRunDataTestEndpoint("card", id, {
          status: "passed",
          tables: {},
          expectations: [],
        });
      }
      setup({ initialRoute });
      const button = await screen.findByRole("button", {
        name: "Run 2 tests in Projects",
      });
      expect(screen.getByRole("button", { name: "Run 3 tests" })).toBeVisible();
      expect(
        screen.queryByRole("button", { name: "Run test Restricted" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Run test Refused" }),
      ).not.toBeInTheDocument();
      tests[0] = {
        ...first,
        last_run: createMockDataTestRun({ id: 103, test_type: "card" }),
      };
      await userEvent.click(button);
      await waitFor(() =>
        expect(fetchMock.callHistory.calls(/-test\/2\/run/)).toHaveLength(1),
      );
      expect(
        await screen.findByRole("link", { name: "Passed" }),
      ).toHaveAttribute(
        "href",
        Urls.dataTestRun(Urls.dataStudioMetricTest(1, 1), 103),
      );
      expect(fetchMock.callHistory.calls(/-test\/1\/run/)).toHaveLength(1);
      expect(fetchMock.callHistory.calls(/-test\/\d+\/run/)).toHaveLength(2);
      expect(
        fetchMock.callHistory.calls(/dependencies|test-suite/),
      ).toHaveLength(0);
    });

    it("filters scope actions to runnable tests and reports a rejected run", async () => {
      setupListDataTestsEndpoint("card", [
        failedTest,
        createMockCardTest({
          id: 2,
          name: "Matches totals",
          last_run: createMockDataTestRun({
            id: 104,
            test_type: "card",
            test_id: 2,
          }),
        }),
        createMockCardTest({ id: 3, name: "Never run" }),
        createMockCardTest({
          id: 4,
          name: "Already running",
          last_run: createMockDataTestRun({
            id: 105,
            test_type: "card",
            test_id: 4,
            status: "started",
            end_time: null,
          }),
        }),
      ]);
      setupRunDataTestEndpointError("card", 2, {
        status: 403,
        body: "Forbidden",
      });
      setup({ initialRoute });
      expect(
        await screen.findByRole("button", { name: "Run 2 tests" }),
      ).toBeVisible();
      const tree = within(screen.getByRole("region", { name: "Test results" }));
      expect(tree.getByText("In progress")).toBeVisible();
      expect(
        tree.queryByRole("link", { name: "In progress" }),
      ).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Filter" }));
      await userEvent.click(
        await screen.findByRole("checkbox", { name: /Passed/ }),
      );
      await userEvent.keyboard("{Escape}");
      expect(screen.queryByText("Never run")).not.toBeInTheDocument();
      expect(screen.queryByText("Has an owner")).not.toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Run 1 test" }));
      expect(await screen.findByText(/Failed to run the test/)).toBeVisible();
      expect(fetchMock.callHistory.calls(/-test\/2\/run/)).toHaveLength(1);
      expect(fetchMock.callHistory.calls(/-test\/\d+\/run/)).toHaveLength(1);
    });

    it("opens a question test, browses runs, and restores the app and exact result through history", async () => {
      setupListDataTestsEndpoint("card", [failedTest]);
      setupCollectionByIdEndpoint({
        collections: [createMockCollection({ id: "root" })],
      });
      setupCardEndpoints(
        createMockCard({ id: 1, type: "question", name: "Projects" }),
      );
      setupGetDataTestEndpoint(
        "card",
        createMockCardTest({
          id: 1,
          entity_id: "shared-id",
          card_id: 1,
          name: "Has an owner",
          can_run: false,
        }),
      );
      const recorded = createMockDataTestRunDetail({
        id: 103,
        test_type: "card",
        test_id: 1,
        status: "failed",
        can_read_result: false,
        result: null,
      });
      setupListDataTestRunsEndpoint(
        createMockListDataTestRunsResponse({ data: [recorded], total: 1 }),
      );
      setupGetDataTestRunEndpoint(recorded);
      const { router } = setup({ initialRoute });
      const testUrl = Urls.dataStudioMetricTest(1, 1);
      const runUrl = Urls.dataTestRun(testUrl, 103);

      await userEvent.click(
        await screen.findByRole("link", { name: "Has an owner" }),
      );
      expect(
        await screen.findByRole("tab", { name: "Overview", selected: true }),
      ).toBeVisible();
      expect(router?.location.pathname).toBe(testUrl);
      expect(screen.getByTestId("card-test-overview")).toHaveTextContent(
        "Has an owner",
      );
      expect(screen.getByRole("button", { name: /Run now/ })).toBeDisabled();
      await userEvent.click(screen.getByRole("tab", { name: "Runs" }));
      expect(
        await screen.findByRole("tab", { name: "Runs", selected: true }),
      ).toBeVisible();
      await userEvent.click(await screen.findByRole("row", { name: /Failed/ }));
      expect(
        await screen.findByText(/permission to see the result/),
      ).toBeVisible();
      expect(router?.location.pathname).toBe(runUrl);
      expect(
        within(screen.getByTestId("data-test-run")).getByRole("link", {
          name: "Projects",
        }),
      ).toHaveAttribute(
        "href",
        Urls.card({ id: 1, name: "Projects", type: "question" }),
      );
      act(() => router?.back());
      expect(
        await screen.findByRole("tab", { name: "Runs", selected: true }),
      ).toBeVisible();
      act(() => router?.forward());
      expect(
        await screen.findByText(/permission to see the result/),
      ).toBeVisible();
      act(() => router?.back());
      await screen.findByRole("tab", { name: "Runs", selected: true });
      act(() => router?.back());
      await screen.findByRole("tab", { name: "Overview", selected: true });
      act(() => router?.back());
      await userEvent.click(
        await screen.findByRole("link", { name: "Failed" }),
      );
      expect(
        await screen.findByText(/permission to see the result/),
      ).toBeVisible();
      expect(router?.location.pathname).toBe(runUrl);
      expect(router?.location.search).toBe("?dataApp=teams");
    });
  });

  it("hides the Tests tab without the data testing plugin", async () => {
    setupDataAppEndpoint(TEAMS_APP);
    setup({ initialRoute: "/data-studio/apps/teams" });

    await screen.findByRole("tab", { name: "Overview" });
    expect(
      screen.queryByRole("tab", { name: "Tests" }),
    ).not.toBeInTheDocument();
  });

  it("doesn't register the tests route without the data testing plugin", async () => {
    setup({ initialRoute: "/data-studio/apps/teams/tests" });

    expect(await screen.findByText("Other page")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/ee/apps/teams")).toBe(false);
  });

  it("opens an app's action from the Actions tab", async () => {
    setupDataAppEndpoint(TEAMS_APP);
    setupCollectionItemsEndpoint({
      collection: { id: TEAMS_APP.resource_collection_id },
      collectionItems: [
        createMockCollectionItem({ id: 12, model: "card", name: "teamList" }),
        createMockCollectionItem({
          id: 21,
          model: "action",
          name: "removeTeam",
        }),
        createMockCollectionItem({
          id: ADD_TEAM_ACTION.id,
          model: "action",
          name: "addTeam",
        }),
      ],
    });
    setupActionEndpoints(ADD_TEAM_ACTION);
    setupTableQueryMetadataEndpoint(TEAMS_TABLE);
    setupDatabaseListEndpoint([DATABASE]);
    const { router } = setup({ initialRoute: "/data-studio/apps/teams" });

    await userEvent.click(await screen.findByRole("tab", { name: "Actions" }));
    expect(await screen.findByText("removeTeam")).toBeInTheDocument();
    expect(screen.queryByText("teamList")).not.toBeInTheDocument();

    await userEvent.click(screen.getByText("addTeam"));

    expect(router?.location.pathname).toBe(
      "/data-studio/apps/teams/actions/22",
    );
    const definition = await screen.findByTestId("data-app-action-definition");
    expect(
      within(definition).getByTestId("data-app-action-header"),
    ).toHaveTextContent("addTeam");
  });

  it("shows the new status after making the app a draft and live again", async () => {
    let storedApp: DataApp = TEAMS_APP;
    fetchMock.get(`path:/api/ee/apps/${TEAMS_APP.slug}`, () => storedApp);
    fetchMock.put(`path:/api/ee/apps/${TEAMS_APP.slug}`, (call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      if (
        typeof body === "object" &&
        body != null &&
        "enabled" in body &&
        typeof body.enabled === "boolean"
      ) {
        storedApp = { ...storedApp, enabled: body.enabled };
        return storedApp;
      }
      return { status: 400 };
    });
    setup({ initialRoute: "/data-studio/apps/teams" });

    expect(
      await within(
        await screen.findByTestId("data-app-about-sidebar"),
      ).findByText("Live"),
    ).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Data app options" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Make draft/ }),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Make draft",
      }),
    );

    expect(
      await within(getAboutSidebar()).findByText("Draft"),
    ).toBeInTheDocument();
    expect(
      within(getAboutSidebar()).queryByText("Live"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Data app options" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Make live/ }),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Make live",
      }),
    );

    expect(
      await within(getAboutSidebar()).findByText("Live"),
    ).toBeInTheDocument();
    expect(
      within(getAboutSidebar()).queryByText("Draft"),
    ).not.toBeInTheDocument();
  });
});
