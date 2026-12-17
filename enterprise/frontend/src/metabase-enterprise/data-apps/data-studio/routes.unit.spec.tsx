import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionEndpoints,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCollectionItemsEndpoint,
  setupDataAppEndpoint,
  setupDataAppGroupsEndpoint,
  setupDataAppRepoStatusEndpoint,
  setupDatabaseListEndpoint,
  setupDependencyGraphsEndpoint,
  setupListDataAppsEndpoint,
  setupListDataTestsEndpoint,
  setupListDataTestsEndpointError,
  setupTableQueryMetadataEndpoint,
  setupUserAcknowledgementEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import type { DataApp } from "metabase-types/api";
import {
  createMockActionTest,
  createMockCard,
  createMockCardDependencyNode,
  createMockCardTest,
  createMockCollectionItem,
  createMockDataApp,
  createMockDataTestRun,
  createMockDatabase,
  createMockDataset,
  createMockField,
  createMockImplicitQueryAction,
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
      expect(tree.queryByText("Failed")).not.toBeInTheDocument();
      expect(tree.getAllByText("No result").length).toBeGreaterThan(0);
      expect(fetchMock.callHistory.called("path:/api/ee/action-test")).toBe(
        false,
      );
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
