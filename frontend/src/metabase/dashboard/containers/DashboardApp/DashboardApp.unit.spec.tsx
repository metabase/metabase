import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { callMockEvent } from "__support__/events";
import {
  parseRequestBody,
  setupActionsEndpoints,
  setupAuditInfoEndpoint,
  setupBookmarksEndpoints,
  setupCardsEndpoints,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDashboardEndpoints,
  setupDashboardQueryMetadataEndpoint,
  setupDashboardStoreEndpoints,
  setupDatabasesEndpoints,
  setupEntityRevisionsEndpoint,
  setupGetDashboardEndpoint,
  setupRevisionsEndpoints,
  setupSearchEndpoints,
  setupTableEndpoints,
  setupUserEndpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import type { DashboardStoreOpts } from "__support__/server-mocks/dashboard";
import { setupDashcardQueryEndpoints } from "__support__/server-mocks/dashcard";
import {
  setupNotificationChannelsEndpoints,
  setupSubscriptionsEndpoint,
} from "__support__/server-mocks/pulse";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForDashboardToLoad,
  within,
} from "__support__/ui";
import { getBeforeUnloadUnsavedMessage } from "metabase/common/hooks/use-before-unload";
import { setSidebar } from "metabase/dashboard/actions";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { DashboardApp } from "metabase/dashboard/containers/DashboardApp/DashboardApp";
import { dashboardSaved } from "metabase/metabot/state";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Dashboard,
  DashboardCard,
  DashboardId,
  DashboardParameterMapping,
  DashboardQueryMetadata,
  Parameter,
  Revision,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockCollectionItem,
  createMockColumn,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockDashboardTab,
  createMockDatabase,
  createMockDataset,
  createMockHeadingDashboardCard,
  createMockParameter,
  createMockParameterMapping,
  createMockTable,
  createMockTextDashboardCard,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PEOPLE,
  PEOPLE_ID,
  PRODUCTS,
  REVIEWS,
  REVIEWS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { createMockRevision } from "metabase-types/api/mocks/revision";
import { isObject } from "metabase-types/guards";

registerVisualizations();

const TEST_COLLECTION = createMockCollection();

const TEST_DATABASE_WITH_ACTIONS = createMockDatabase({
  settings: { "database-enable-actions": true },
});

const TEST_COLLECTION_ITEM = createMockCollectionItem({
  collection: TEST_COLLECTION,
  model: "dataset",
});

const TEST_CARD = createMockCard();

const TEST_TABLE = createMockTable();

const TestHome = () => <div />;

interface Options {
  dashboard?: Partial<Dashboard>;
  slug?: string;
  currentUser?: User;
  /** Holds the dashboard response until `resolveDashboard` is called. */
  deferDashboard?: boolean;
  /** Holds the query metadata response until `resolveQueryMetadata` is called. */
  deferQueryMetadata?: boolean;
  /** Leaves the dashboard in the store as if it was loaded right before the page opened. */
  isPrefetched?: boolean;
  queryMetadata?: DashboardQueryMetadata;
  /** Changes how the dashboard store answers GET and PUT. */
  dashboardStore?: DashboardStoreOpts;
}

function renderDashboardApp({
  dashboard,
  slug,
  deferQueryMetadata = false,
  currentUser = createMockUser(),
  deferDashboard = false,
  isPrefetched = false,
  queryMetadata = createMockDashboardQueryMetadata({
    databases: [TEST_DATABASE_WITH_ACTIONS],
  }),
  dashboardStore,
}: Options = {}) {
  const mockDashboard = createMockDashboard(dashboard);
  const dashboardId = mockDashboard.id;
  const queryMetadataRequest = defer();
  const dashboardRequest = defer();

  setupNotificationChannelsEndpoints({});

  setupDatabasesEndpoints([TEST_DATABASE_WITH_ACTIONS]);
  if (deferDashboard) {
    setupGetDashboardEndpoint(dashboardId, () =>
      dashboardRequest.promise.then(() => mockDashboard),
    );
  } else {
    setupDashboardStoreEndpoints(mockDashboard, dashboardStore);
  }
  if (deferQueryMetadata) {
    setupDashboardQueryMetadataEndpoint(mockDashboard, () =>
      queryMetadataRequest.promise.then(() => queryMetadata),
    );
  } else {
    setupDashboardQueryMetadataEndpoint(mockDashboard, queryMetadata);
  }
  setupCollectionsEndpoints({ collections: [] });
  setupCollectionItemsEndpoint({
    collection: TEST_COLLECTION,
    collectionItems: [],
  });
  setupSearchEndpoints([TEST_COLLECTION_ITEM]);
  setupCardsEndpoints([TEST_CARD]);
  setupTableEndpoints(TEST_TABLE);

  setupBookmarksEndpoints([]);
  setupActionsEndpoints([]);

  const mockEventListener = jest.spyOn(window, "addEventListener");

  const DashboardAppContainer = (props: any) => {
    return (
      <main>
        <link rel="icon" />
        <DashboardApp {...props} />
      </main>
    );
  };

  const { router, store } = renderWithProviders(
    <>
      <Route path="/" element={<TestHome />} />
      <Route path="/dashboard/:slug" element={<DashboardAppContainer />} />
    </>,
    {
      initialRoute: `/dashboard/${slug ?? dashboardId}`,
      withRouter: true,
      storeInitialState: {
        currentUser,
        dashboard: createMockDashboardState({
          // The page opens with the first location the router reports.
          prefetchedDashboard: isPrefetched
            ? { dashboard: mockDashboard, isNavigationPending: true }
            : null,
        }),
        entities: createMockEntitiesState({
          databases: [TEST_DATABASE_WITH_ACTIONS],
        }),
        settings: mockSettings({ "site-url": "http://localhost:3000" }),
      },
    },
  );

  return {
    dashboardId,
    router: checkNotNull(router),
    store,
    mockEventListener,
    resolveQueryMetadata: () => queryMetadataRequest.resolve(),
    resolveDashboard: () => dashboardRequest.resolve(),
  };
}

async function setup(options: Options = {}) {
  const view = renderDashboardApp(options);

  await waitForDashboardToLoad();

  return view;
}

describe("DashboardApp", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  describe("beforeunload events", () => {
    afterEach(() => {
      jest.clearAllMocks();
    });

    it("should have a beforeunload event when the user tries to leave a dirty dashboard", async function () {
      const { mockEventListener } = await setup();

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));
      await userEvent.click(screen.getByTestId("dashboard-name-heading"));
      await userEvent.type(screen.getByTestId("dashboard-name-heading"), "a");
      // need to click away from the input to trigger the isDirty flag
      await userEvent.tab();

      const mockEvent = callMockEvent(mockEventListener, "beforeunload");

      expect(mockEvent.preventDefault).toHaveBeenCalled();
      expect(mockEvent.returnValue).toEqual(getBeforeUnloadUnsavedMessage());
    });

    it("should not have a beforeunload event when the dashboard is unedited", async function () {
      const { mockEventListener } = await setup();

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));

      const mockEvent = callMockEvent(mockEventListener, "beforeunload");
      expect(mockEvent.preventDefault).not.toHaveBeenCalled();
      expect(mockEvent.returnValue).toBe(undefined);
    });

    it("does not show custom warning modal when leaving with no changes via SPA navigation", async () => {
      const { dashboardId, router } = await setup();

      act(() => {
        router.navigate("/");
        router.navigate(`/dashboard/${dashboardId}`);
      });

      await waitForDashboardToLoad();

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));

      act(() => {
        router.back();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("shows custom warning modal when leaving with unsaved changes via SPA navigation", async () => {
      const { dashboardId, router } = await setup();

      act(() => {
        router.navigate("/");
        router.navigate(`/dashboard/${dashboardId}`);
      });

      await waitForDashboardToLoad();

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await userEvent.click(screen.getByTestId("dashboard-name-heading"));
      await userEvent.type(screen.getByTestId("dashboard-name-heading"), "a");
      await userEvent.tab(); // need to click away from the input to trigger the isDirty flag

      act(() => {
        router.back();
      });

      expect(
        await screen.findByTestId("leave-confirmation"),
      ).toBeInTheDocument();
    });

    it("does not show custom warning modal when leaving with no changes via Cancel button", async () => {
      await setup();

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("shows custom warning modal when leaving with unsaved changes via Cancel button", async () => {
      await setup();

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));
      await userEvent.click(screen.getByTestId("dashboard-name-heading"));
      await userEvent.type(screen.getByTestId("dashboard-name-heading"), "a");
      await userEvent.tab(); // need to click away from the input to trigger the isDirty flag

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
    });
  });

  describe("empty dashboard", () => {
    it("should prompt the user to add a question if they have write access", async () => {
      await setup();

      expect(screen.getByText(/add a chart/i)).toBeInTheDocument();
    });

    it("should show an empty state without the 'add a question' prompt if the user lacks write access", async () => {
      await setup({ dashboard: { can_write: false } });

      expect(screen.getByText("This dashboard is empty")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Add a chart" }),
      ).not.toBeInTheDocument();
    });

    describe("in editing mode", () => {
      const NO_CREATE_PROMPT =
        "Browse your collections to find and add existing questions.";
      const CREATE_PROMPT =
        "Create a new question or browse your collections for an existing one.";

      const userWithPermissions = (canCreateQueries: boolean) =>
        createMockUser({
          permissions: createMockUserPermissions({
            can_create_queries: canCreateQueries,
            can_create_native_queries: false,
          }),
        });

      it("should suggest creating a question to a user who can create queries", async () => {
        await setup({ currentUser: userWithPermissions(true) });

        await userEvent.click(screen.getByLabelText("Edit dashboard"));

        expect(screen.getByText(CREATE_PROMPT)).toBeInTheDocument();
        expect(screen.queryByText(NO_CREATE_PROMPT)).not.toBeInTheDocument();
      });

      it("should not suggest creating a question to a user who cannot create queries on an empty dashboard (metabase#44937)", async () => {
        await setup({ currentUser: userWithPermissions(false) });

        await userEvent.click(screen.getByLabelText("Edit dashboard"));

        expect(screen.getByText(NO_CREATE_PROMPT)).toBeInTheDocument();
        expect(screen.queryByText(CREATE_PROMPT)).not.toBeInTheDocument();
      });

      it("should not suggest creating a question to a user who cannot create queries on an empty tab (metabase#44937)", async () => {
        await setup({
          currentUser: userWithPermissions(false),
          dashboard: {
            tabs: [
              createMockDashboardTab({ id: 1, name: "Tab 1" }),
              createMockDashboardTab({ id: 2, name: "Tab 2" }),
            ],
            dashcards: [
              createMockTextDashboardCard({
                id: 1,
                dashboard_tab_id: 1,
                text: "Card on the first tab",
              }),
            ],
          },
        });

        await userEvent.click(screen.getByLabelText("Edit dashboard"));
        expect(screen.queryByText(NO_CREATE_PROMPT)).not.toBeInTheDocument();

        await userEvent.click(screen.getByRole("tab", { name: "Tab 2" }));

        expect(await screen.findByText(NO_CREATE_PROMPT)).toBeInTheDocument();
        expect(screen.queryByText(CREATE_PROMPT)).not.toBeInTheDocument();
      });
    });
  });

  it("should let the values of a filter be edited once the filter linked to it is removed (metabase#49556)", async () => {
    const targetParameter = createMockParameter({
      id: "target",
      name: "Target",
      slug: "target",
      type: "category",
      filteringParameters: ["source"],
    });
    const sourceParameter = createMockParameter({
      id: "source",
      name: "Source",
      slug: "source",
      type: "category",
    });
    setupSubscriptionsEndpoint([]);
    await setup({
      dashboard: { parameters: [targetParameter, sourceParameter] },
    });

    await userEvent.click(screen.getByLabelText("Edit dashboard"));
    const filters = screen.getByTestId("fixed-width-filters");

    await userEvent.click(within(filters).getByText("Target"));
    const sidebar = await screen.findByTestId("dashboard-parameter-sidebar");
    expect(
      within(sidebar).getByRole("button", { name: "Edit" }),
    ).toBeDisabled();

    await userEvent.click(within(filters).getByText("Source"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Remove" }),
    );
    await waitFor(() =>
      expect(within(filters).queryByText("Source")).not.toBeInTheDocument(),
    );

    await userEvent.click(within(filters).getByText("Target"));
    expect(
      within(
        await screen.findByTestId("dashboard-parameter-sidebar"),
      ).getByRole("button", { name: "Edit" }),
    ).toBeEnabled();
  });

  it("should not show an error when the fetch of a dashboard is cancelled by opening another one (metabase#47170)", async () => {
    const otherDashboard = createMockDashboard({
      id: 2,
      name: "Dashboard A",
    });
    setupDashboardEndpoints(otherDashboard);
    setupDashboardQueryMetadataEndpoint(
      otherDashboard,
      createMockDashboardQueryMetadata(),
    );

    const { router, store, resolveDashboard } = renderDashboardApp({
      deferDashboard: true,
    });

    try {
      expect(
        await screen.findByTestId("dashboard-header-skeleton"),
      ).toBeInTheDocument();

      act(() => {
        router.navigate(`/dashboard/${otherDashboard.id}`);
      });

      await waitForDashboardToLoad();
      expect(
        await screen.findByDisplayValue(otherDashboard.name),
      ).toBeInTheDocument();
      expect(
        screen.queryByText("Something’s gone wrong"),
      ).not.toBeInTheDocument();
      expect(store.getState().app.errorPage).toBeNull();
    } finally {
      resolveDashboard();
    }
  });

  describe("archived dashboard", () => {
    const getDashboardHeader = () => screen.getByTestId("dashboard-header");

    it("shows the editing actions of a dashboard that is not archived", async () => {
      await setup({ dashboard: { archived: false } });

      expect(screen.queryByTestId("archive-banner")).not.toBeInTheDocument();
      const header = getDashboardHeader();
      expect(within(header).getByLabelText("pencil icon")).toBeInTheDocument();
      expect(
        within(header).getByTestId("sharing-menu-button"),
      ).toBeInTheDocument();
      expect(
        within(header).getByLabelText("bookmark icon"),
      ).toBeInTheDocument();
      expect(
        within(header).getByLabelText("ellipsis icon"),
      ).toBeInTheDocument();
    });

    it("shows the archive banner and hides the editing actions of an archived dashboard", async () => {
      await setup({ dashboard: { archived: true } });

      expect(screen.getByTestId("archive-banner")).toBeInTheDocument();
      expect(
        screen.getByText("This dashboard is in the trash."),
      ).toBeInTheDocument();
      const header = getDashboardHeader();
      expect(
        within(header).queryByLabelText("pencil icon"),
      ).not.toBeInTheDocument();
      expect(
        within(header).queryByTestId("sharing-menu-button"),
      ).not.toBeInTheDocument();
      expect(
        within(header).queryByLabelText("clock icon"),
      ).not.toBeInTheDocument();
      expect(
        within(header).queryByLabelText("bookmark icon"),
      ).not.toBeInTheDocument();
      expect(
        within(header).queryByLabelText("ellipsis icon"),
      ).not.toBeInTheDocument();
    });
  });

  /**
   * passing the same uuid in the URL is required to enable metadata cache
   * sharing on BE
   */
  it("should pass dashboard_load_id to dashboard and query_metadata endpoints", async () => {
    const { dashboardId } = await setup();

    const dashboardURL = fetchMock.callHistory.lastCall(
      `path:/api/dashboard/${dashboardId}`,
    )?.url;
    const queryMetadataURL = fetchMock.callHistory.lastCall(
      `path:/api/dashboard/${dashboardId}/query_metadata`,
    )?.url;

    const dashboardSearchParams = new URLSearchParams(
      dashboardURL?.split("?")[1],
    );
    const queryMetadataSearchParams = new URLSearchParams(
      queryMetadataURL?.split("?")[1],
    );

    expect(dashboardSearchParams.get("dashboard_load_id")).toHaveLength(36); // uuid length
    expect(queryMetadataSearchParams.get("dashboard_load_id")).toHaveLength(36); // uuid length

    expect(queryMetadataSearchParams.get("dashboard_load_id")).toEqual(
      dashboardSearchParams.get("dashboard_load_id"),
    );
  });

  describe("prefetched dashboard", () => {
    it("loads a dashboard fetched right before the page opened without requesting it again", async () => {
      const { dashboardId, store } = await setup({
        dashboard: { name: "E-commerce insights" },
        isPrefetched: true,
      });

      expect(
        await screen.findByDisplayValue("E-commerce insights"),
      ).toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls(`path:/api/dashboard/${dashboardId}`),
      ).toHaveLength(0);
      expect(store.getState().dashboard.prefetchedDashboard).toBeNull();
    });

    it("draws the dashboard's real card layout while the rest of it loads", async () => {
      const { resolveQueryMetadata } = renderDashboardApp({
        dashboard: {
          dashcards: [
            createMockHeadingDashboardCard({ id: 1, text: "Heading" }),
            createMockTextDashboardCard({
              id: 2,
              text: "First line\nSecond line",
            }),
          ],
        },
        deferQueryMetadata: true,
        isPrefetched: true,
      });

      try {
        // These can only come from the dashboard's own layout.
        expect(
          await screen.findAllByTestId("dashboard-skeleton-text"),
        ).toHaveLength(2);
      } finally {
        resolveQueryMetadata();
      }

      await waitForDashboardToLoad();
    });

    it("requests the dashboard again on the next visit", async () => {
      const { dashboardId, router } = await setup({ isPrefetched: true });

      act(() => {
        router.navigate("/");
      });
      act(() => {
        router.navigate(`/dashboard/${dashboardId}`);
      });
      await waitForDashboardToLoad();

      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(`path:/api/dashboard/${dashboardId}`),
        ).toHaveLength(1),
      );
    });
  });

  it("should show the error page instead of an endless loader for a non-numeric slug (metabase#78725)", async () => {
    const { store } = await setup({ slug: "thisisinvalid" });

    expect(screen.queryByText("Loading…")).not.toBeInTheDocument();
    expect(store.getState().app.errorPage).toMatchObject({ status: 404 });
  });

  describe("loading state (DSN-749)", () => {
    it("renders the dashboard with skeletons, instead of a loading spinner, while it loads", async () => {
      renderDashboardApp();

      // The real dashboard page renders right away, with skeletons for its
      // header and grid, and a loading spinner is never shown: the only
      // loading indicators are the ones those skeletons announce.
      expect(screen.getByTestId("dashboard")).toBeInTheDocument();
      const headerSkeleton = screen.getByTestId("dashboard-header-skeleton");
      const gridSkeleton = screen.getByTestId("dashboard-grid-skeleton");
      const loadingIndicators = screen.getAllByTestId("loading-indicator");
      expect(loadingIndicators).toHaveLength(2);
      expect(loadingIndicators[0]).toContainElement(headerSkeleton);
      expect(gridSkeleton).toContainElement(loadingIndicators[1]);

      // Once the dashboard arrives, its real header and grid replace them.
      await waitForDashboardToLoad();
      expect(screen.getByTestId("dashboard-header")).toBeInTheDocument();
    });

    it("switches to the dashboard's real card layout as soon as it is known, before the load finishes", async () => {
      const { resolveQueryMetadata } = renderDashboardApp({
        dashboard: {
          dashcards: [
            createMockHeadingDashboardCard({ id: 1, text: "Heading" }),
            createMockTextDashboardCard({
              id: 2,
              text: "First line\nSecond line",
            }),
          ],
        },
        deferQueryMetadata: true,
      });

      try {
        // These can only come from the dashboard's own layout, drawn while
        // its query metadata loads.
        expect(
          await screen.findAllByTestId("dashboard-skeleton-text"),
        ).toHaveLength(2);
      } finally {
        resolveQueryMetadata();
      }

      await waitForDashboardToLoad();
      expect(
        screen.queryByTestId("dashboard-skeleton-text"),
      ).not.toBeInTheDocument();
    });

    it("draws the cards as a skeleton while a dashboard that's already open is fetched again", async () => {
      const dashboard = createMockDashboard({
        dashcards: [createMockHeadingDashboardCard({ id: 1, text: "Heading" })],
      });
      const refetch = defer();
      const { dashboardId } = await setup({ dashboard });
      expect(screen.getByTestId("dashcard")).toBeInTheDocument();

      fetchMock.modifyRoute(`dashboard-store-${dashboardId}-get`, {
        response: () => refetch.promise.then(() => dashboard),
      });
      // Cancelling an edit fetches the dashboard again
      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await userEvent.click(
        within(screen.getByTestId("edit-bar")).getByRole("button", {
          name: "Cancel",
        }),
      );

      // The cards are off screen, so nothing can act on them, and their
      // skeletons stand where they were
      expect(
        await screen.findByTestId("dashboard-skeleton-text"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("dashcard")).not.toBeInTheDocument();

      refetch.resolve();

      expect(await screen.findByTestId("dashcard")).toBeInTheDocument();
      expect(
        screen.queryByTestId("dashboard-skeleton-text"),
      ).not.toBeInTheDocument();
    });
  });

  describe("title and description", () => {
    const ORIGINAL_NAME = "Amazing Dashboard";
    const NEW_NAME = "Renamed";
    const NEW_DESCRIPTION = "Foo Bar";

    const getUpdateCalls = (dashboardId: DashboardId) =>
      fetchMock.callHistory.calls(`path:/api/dashboard/${dashboardId}`, {
        method: "PUT",
      });

    // Waits a while to make sure that no other update request is sent later
    const expectNoMoreUpdates = async (
      dashboardId: DashboardId,
      count: number,
    ) => {
      await expect(
        waitFor(
          () =>
            expect(getUpdateCalls(dashboardId).length).toBeGreaterThan(count),
          { timeout: 1000 },
        ),
      ).rejects.toThrow();
      expect(getUpdateCalls(dashboardId)).toHaveLength(count);
    };

    const getUpdateBody = async (
      dashboardId: DashboardId,
      index: number,
    ): Promise<unknown> => {
      const body: unknown = JSON.parse(
        String(getUpdateCalls(dashboardId)[index].options.body),
      );
      return body;
    };

    const getTitleInput = () => screen.getByTestId("dashboard-name-heading");

    async function renameTitle(name: string) {
      await userEvent.clear(getTitleInput());
      await userEvent.type(getTitleInput(), name);
      await userEvent.tab();
    }

    async function typeDescription(text: string) {
      const sidesheet = await screen.findByTestId("sidesheet");
      await userEvent.click(within(sidesheet).getByTestId("editable-text"));
      await userEvent.type(
        within(sidesheet).getByPlaceholderText("Add description"),
        text,
      );
    }

    beforeEach(() => {
      setupRevisionsEndpoints([]);
      setupUsersEndpoints([createMockUser()]);
      setupAuditInfoEndpoint();
    });

    it("should update the name and the description without entering the edit mode (metabase#31721)", async () => {
      const { dashboardId } = await setup({
        dashboard: { name: ORIGINAL_NAME },
      });

      await renameTitle(NEW_NAME);
      await waitFor(() => expect(getUpdateCalls(dashboardId)).toHaveLength(1));
      expect(await getUpdateBody(dashboardId, 0)).toEqual({ name: NEW_NAME });
      expect(getTitleInput()).toHaveValue(NEW_NAME);
      expect(screen.queryByTestId("edit-bar")).not.toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("More info"));
      await typeDescription(NEW_DESCRIPTION);
      await userEvent.tab();
      await waitFor(() => expect(getUpdateCalls(dashboardId)).toHaveLength(2));
      expect(await getUpdateBody(dashboardId, 1)).toEqual({
        description: NEW_DESCRIPTION,
      });
      expect(
        within(screen.getByTestId("sidesheet")).getByText(NEW_DESCRIPTION),
      ).toBeInTheDocument();

      await userEvent.click(
        within(screen.getByTestId("sidesheet")).getByRole("button", {
          name: "Close",
        }),
      );
      await expectNoMoreUpdates(dashboardId, 2);
    });

    it("should revert the title and the description changes on Escape", async () => {
      const { dashboardId } = await setup({
        dashboard: { name: ORIGINAL_NAME, description: NEW_DESCRIPTION },
      });

      await userEvent.type(getTitleInput(), "Whatever{Escape}");
      expect(getTitleInput()).toHaveValue(ORIGINAL_NAME);

      await userEvent.click(screen.getByLabelText("More info"));
      await typeDescription("Baz{Escape}");
      expect(
        within(screen.getByTestId("sidesheet")).getByText(NEW_DESCRIPTION),
      ).toBeInTheDocument();

      expect(getUpdateCalls(dashboardId)).toHaveLength(0);
    });

    it("should revert the title change when editing is cancelled", async () => {
      const { dashboardId } = await setup({
        dashboard: { name: ORIGINAL_NAME },
      });

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await renameTitle(NEW_NAME);
      await userEvent.click(
        within(screen.getByTestId("edit-bar")).getByRole("button", {
          name: "Cancel",
        }),
      );
      await userEvent.click(
        within(await screen.findByTestId("leave-confirmation")).getByRole(
          "button",
          { name: "Discard changes" },
        ),
      );

      await waitFor(() =>
        expect(screen.queryByTestId("edit-bar")).not.toBeInTheDocument(),
      );
      // Cancel hides the edit bar before the refetch restores the title
      await waitFor(() => expect(getTitleInput()).toHaveValue(ORIGINAL_NAME));
      expect(getUpdateCalls(dashboardId)).toHaveLength(0);
    });

    it("should keep the edit mode when the title is changed and save it with the dashboard", async () => {
      const { dashboardId } = await setup({
        dashboard: { name: ORIGINAL_NAME },
      });

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await renameTitle(NEW_NAME);
      expect(screen.getByTestId("edit-bar")).toBeInTheDocument();
      expect(getUpdateCalls(dashboardId)).toHaveLength(0);

      await userEvent.click(
        within(screen.getByTestId("edit-bar")).getByRole("button", {
          name: "Save",
        }),
      );
      await waitFor(() => expect(getUpdateCalls(dashboardId)).toHaveLength(1));
      expect(await getUpdateBody(dashboardId, 0)).toMatchObject({
        name: NEW_NAME,
      });
    });

    it("should save the description right away in the edit mode", async () => {
      const { dashboardId } = await setup({
        dashboard: {
          "last-edit-info": {
            id: 1,
            email: "user@metabase.test",
            first_name: "Testy",
            last_name: "Tableton",
            timestamp: "2024-01-01T00:00:00Z",
          },
        },
      });

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      // The only way to open the info sidebar in the edit mode
      await userEvent.click(
        within(screen.getByTestId("dashboard-header")).getByText(/^Edited/),
      );
      await typeDescription(NEW_DESCRIPTION);
      await userEvent.tab();
      await waitFor(() => expect(getUpdateCalls(dashboardId)).toHaveLength(1));
      expect(await getUpdateBody(dashboardId, 0)).toEqual({
        description: NEW_DESCRIPTION,
      });
      expect(screen.getByTestId("edit-bar")).toBeInTheDocument();

      await userEvent.click(
        within(screen.getByTestId("sidesheet")).getByRole("button", {
          name: "Close",
        }),
      );
      await userEvent.click(
        within(screen.getByTestId("edit-bar")).getByRole("button", {
          name: "Save",
        }),
      );
      await waitFor(() => expect(getUpdateCalls(dashboardId)).toHaveLength(2));
    });
  });

  it("should not allow to enter a dashboard name longer than 254 characters", async () => {
    await setup();

    const input = await screen.findByPlaceholderText("Add title");
    await userEvent.clear(input);
    await userEvent.paste("A".repeat(256));

    expect(input).toHaveValue("A".repeat(254));
  });

  describe("Metabot saves", () => {
    const dashboardFetches = (dashboardId: DashboardId) =>
      fetchMock.callHistory.calls(`path:/api/dashboard/${dashboardId}`).length;

    const metabotSaves = (dashboardId: DashboardId) =>
      dashboardSaved({ dashboardId, saveId: "call-1" });

    it("reloads the dashboard when Metabot saves it", async () => {
      const { dashboardId, store } = await setup();
      const fetchesBefore = dashboardFetches(dashboardId);

      act(() => {
        store.dispatch(metabotSaves(dashboardId));
      });

      await waitFor(() =>
        expect(dashboardFetches(dashboardId)).toBeGreaterThan(fetchesBefore),
      );
    });

    it("keeps the open sidebar when it reloads", async () => {
      const { dashboardId, store } = await setup();
      // the info sidebar loads the dashboard's history and its last editor
      setupRevisionsEndpoints([]);
      setupUserEndpoints(createMockUser({ id: 1 }));
      act(() => {
        store.dispatch(setSidebar({ name: SIDEBAR_NAME.info }));
      });
      const fetchesBefore = dashboardFetches(dashboardId);

      act(() => {
        store.dispatch(metabotSaves(dashboardId));
      });

      await waitFor(() =>
        expect(dashboardFetches(dashboardId)).toBeGreaterThan(fetchesBefore),
      );
      expect(store.getState().dashboard.sidebar.name).toBe(SIDEBAR_NAME.info);
    });

    it("doesn't reload a dashboard being edited", async () => {
      const { dashboardId, store } = await setup();
      await userEvent.click(await screen.findByLabelText("Edit dashboard"));
      const fetchesBefore = dashboardFetches(dashboardId);

      act(() => {
        store.dispatch(metabotSaves(dashboardId));
      });

      expect(dashboardFetches(dashboardId)).toBe(fetchesBefore);
      expect(
        screen.getByText(/You're editing this dashboard/),
      ).toBeInTheDocument();
    });
  });

  describe("last edit info", () => {
    const DASHBOARD_ID = 11;
    const CURRENT_USER_INFO = {
      id: 1,
      first_name: "Testy",
      last_name: "McTestface",
      email: "testy@metabase.test",
    };
    const CURRENT_USER = createMockUser(CURRENT_USER_INFO);
    const OTHER_EDITOR_INFO = {
      id: 2,
      first_name: "Robert",
      last_name: "Tableton",
      email: "robert@metabase.test",
    };

    // Mirrors the backend: the last editor and edit time change only when the
    // PUT for this dashboard renames it.
    function setupLastEditInfo() {
      return setup({
        dashboard: {
          id: DASHBOARD_ID,
          name: "Orders in a dashboard",
          "last-edit-info": {
            ...OTHER_EDITOR_INFO,
            timestamp: "2023-05-17T13:33:30.198622-07:00",
          },
        },
        currentUser: CURRENT_USER,
        dashboardStore: {
          updateDashboard: (storedDashboard, body) =>
            typeof body.name === "string"
              ? {
                  ...storedDashboard,
                  name: body.name,
                  "last-edit-info": {
                    ...CURRENT_USER_INFO,
                    timestamp: new Date().toISOString(),
                  },
                }
              : null,
        },
      });
    }

    const getLastEditInfo = () =>
      within(screen.getByTestId("dashboard-header")).getByTestId(
        "revision-history-button",
      );

    it("shows the last editor's name, and the edit moment and 'you' after the current user renames the dashboard", async () => {
      await setupLastEditInfo();

      expect(getLastEditInfo()).toHaveTextContent(
        /^Edited \d+ years ago by Robert Tableton$/,
      );

      const heading = screen.getByTestId("dashboard-name-heading");
      expect(heading).toHaveValue("Orders in a dashboard");
      await userEvent.clear(heading);
      await userEvent.type(heading, "Dash");
      await userEvent.tab();

      await waitFor(() =>
        expect(getLastEditInfo()).toHaveTextContent(
          "Edited a few seconds ago by you",
        ),
      );
      const putCalls = fetchMock.callHistory.calls(
        `path:/api/dashboard/${DASHBOARD_ID}`,
        { method: "PUT" },
      );
      expect(putCalls).toHaveLength(1);
      const body: unknown = JSON.parse(String(putCalls[0].options.body));
      expect(body).toEqual({ name: "Dash" });
    });
  });

  describe("revision history", () => {
    const DASHBOARD_ID = 10;
    const CREATION_REVISION = createMockRevision({
      id: 1,
      description: "created this",
      is_creation: true,
    });
    const RENAME_REVISION = createMockRevision({
      id: 2,
      description: "renamed this Dashboard",
      is_creation: false,
      timestamp: "2023-05-17T13:33:30.198622-07:00",
      user: {
        id: 2,
        first_name: "Robert",
        last_name: "Tableton",
        common_name: "Robert Tableton",
      },
    });

    interface RevisionHistorySetupOpts {
      canWrite?: boolean;
      revisions: Revision[];
    }

    // Mirrors the backend: only a PUT that reaches the server records a revision.
    async function setupRevisionHistory({
      canWrite = true,
      revisions,
    }: RevisionHistorySetupOpts) {
      let currentRevisions = revisions;
      setupEntityRevisionsEndpoint(
        "dashboard",
        DASHBOARD_ID,
        () => currentRevisions,
      );
      setupUserEndpoints(createMockUser({ id: 1 }));

      return setup({
        dashboard: { id: DASHBOARD_ID, can_write: canWrite },
        dashboardStore: {
          updateDashboard: (storedDashboard, body) => {
            currentRevisions = [RENAME_REVISION, ...currentRevisions];
            return Object.assign({}, storedDashboard, body);
          },
        },
      });
    }

    const dashboardPutCalls = () =>
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD_ID}`, {
        method: "PUT",
      });

    const openRevisionHistory = async () => {
      await userEvent.click(
        within(screen.getByTestId("dashboard-header")).getByLabelText(
          "More info",
        ),
      );
      return screen.findByTestId("dashboard-history-list");
    };

    const saveWithoutChanges = async () => {
      await userEvent.click(await screen.findByLabelText("Edit dashboard"));
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(
        await screen.findByLabelText("Edit dashboard"),
      ).toBeInTheDocument();
    };

    it("should not save or add a revision when the dashboard is saved without changes (metabase#1926)", async () => {
      await setupRevisionHistory({ revisions: [CREATION_REVISION] });

      await saveWithoutChanges();
      await saveWithoutChanges();

      expect(dashboardPutCalls()).toHaveLength(0);
      const history = await openRevisionHistory();
      const events = await within(history).findAllByTestId(
        "revision-history-event",
      );
      expect(events).toHaveLength(1);
      expect(events[0]).toHaveTextContent("You created this");
      expect(
        within(history).queryByTestId("question-revert-button"),
      ).not.toBeInTheDocument();
    });

    it("should save and add a revision when the dashboard has changes", async () => {
      await setupRevisionHistory({ revisions: [CREATION_REVISION] });

      await userEvent.click(await screen.findByLabelText("Edit dashboard"));
      const heading = screen.getByTestId("dashboard-name-heading");
      await userEvent.clear(heading);
      await userEvent.type(heading, "Renamed dashboard");
      await userEvent.tab();
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await screen.findByLabelText("Edit dashboard");

      expect(dashboardPutCalls()).toHaveLength(1);
      const body: unknown = JSON.parse(
        String(dashboardPutCalls()[0].options.body),
      );
      expect(body).toMatchObject({ name: "Renamed dashboard" });
      const history = await openRevisionHistory();
      expect(
        await within(history).findAllByTestId("revision-history-event"),
      ).toHaveLength(2);
    });

    it("should not show revert buttons to a user who cannot write to the dashboard (metabase#13229)", async () => {
      await setupRevisionHistory({
        canWrite: false,
        revisions: [RENAME_REVISION, CREATION_REVISION],
      });

      const history = await openRevisionHistory();

      expect(
        await within(history).findAllByTestId("revision-history-event"),
      ).toHaveLength(2);
      expect(
        within(history).getByText("Robert Tableton renamed this Dashboard"),
      ).toBeInTheDocument();
      expect(
        within(history).queryByTestId("question-revert-button"),
      ).not.toBeInTheDocument();
    });

    it("should show revert buttons for earlier versions to a user who can write to the dashboard", async () => {
      await setupRevisionHistory({
        revisions: [RENAME_REVISION, CREATION_REVISION],
      });

      const history = await openRevisionHistory();

      expect(
        await within(history).findAllByTestId("revision-history-event"),
      ).toHaveLength(2);
      expect(
        within(history).getAllByTestId("question-revert-button"),
      ).toHaveLength(1);
      expect(
        within(history).getByRole("button", {
          name: "revert to You created this",
        }),
      ).toBeInTheDocument();
    });
  });

  describe("filters mapped to SQL question variables", () => {
    const RATING_PARAMETER = createMockParameter({
      id: "10c0d4ba",
      name: "Rating",
      slug: "rating",
      type: "number/=",
      sectionId: "number",
    });
    const NUMBER_PARAMETER = createMockParameter({
      id: "f8ec7c71",
      name: "Number",
      slug: "number",
      type: "number/=",
      sectionId: "number",
    });
    const SQL_CARD = createMockCard({
      id: 2,
      name: "Question 1",
      display: "table",
      query_type: "native",
      dataset_query: Lib.toJsQuery(
        Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
          query:
            "SELECT * from products where true [[ and price > {{price}}]] [[ and rating > {{rating}} ]] limit 5;",
          templateTags: {
            price: {
              type: "number",
              name: "price",
              id: "b22a5ce2-fe1d-44e3-8df4-f8951f7921bc",
              "display-name": "Price",
            },
            rating: {
              type: "number",
              name: "rating",
              id: "68821a54-f0f3-4f09-8c32-6f7c0e5e5399",
              "display-name": "Rating",
            },
          },
        }),
      ),
    });
    const RATING_MAPPING = createMockParameterMapping({
      parameter_id: RATING_PARAMETER.id,
      card_id: SQL_CARD.id,
      target: ["variable", ["template-tag", "rating"]],
    });
    const PRICE_MAPPING = createMockParameterMapping({
      parameter_id: NUMBER_PARAMETER.id,
      card_id: SQL_CARD.id,
      target: ["variable", ["template-tag", "price"]],
    });
    const SQL_DASHCARD = createMockDashboardCard({
      id: 3,
      dashboard_id: 1,
      card_id: SQL_CARD.id,
      card: SQL_CARD,
      size_x: 16,
      size_y: 8,
      parameter_mappings: [RATING_MAPPING, PRICE_MAPPING],
    });
    const DASHCARD_QUERY_URL = `path:/api/dashboard/1/dashcard/${SQL_DASHCARD.id}/card/${SQL_CARD.id}/query`;

    const isEqual = (a: unknown, b: unknown) =>
      JSON.stringify(a) === JSON.stringify(b);

    // Like the backend, only rows matching both variables come back
    function setupSqlDashcardQueryEndpoint() {
      setupDashcardQueryEndpoints(1, SQL_DASHCARD, (call) => {
        const body = parseRequestBody(call);
        const parameters: unknown[] =
          isObject(body) && Array.isArray(body.parameters)
            ? body.parameters
            : [];
        const valueOf = (id: string, tag: string) =>
          parameters
            .filter(isObject)
            .find(
              (parameter) =>
                parameter.id === id &&
                isEqual(parameter.target, ["variable", ["template-tag", tag]]),
            )?.value;
        const isFiltered =
          isEqual(valueOf(NUMBER_PARAMETER.id, "price"), ["95"]) &&
          isEqual(valueOf(RATING_PARAMETER.id, "rating"), ["3.8"]);

        return createMockDataset({
          data: {
            cols: [
              createMockColumn({ name: "PRICE", display_name: "Price" }),
              createMockColumn({ name: "RATING", display_name: "Rating" }),
            ],
            rows: isFiltered
              ? [
                  [98.82, 4.3],
                  [95.93, 4.4],
                ]
              : [],
          },
        });
      });
    }

    function getFilterInput(name: string) {
      return within(screen.getByLabelText(name)).getByRole("textbox");
    }

    // Like the backend, a saved dashboard comes back with full dashcards
    function updateSqlDashboard(
      storedDashboard: Dashboard,
      body: Record<string, unknown>,
    ): Dashboard | null {
      if (!Array.isArray(body.dashcards)) {
        return null;
      }
      const dashcards: unknown[] = body.dashcards;
      return {
        ...storedDashboard,
        dashcards: dashcards
          .filter(isObject)
          .map((dashcard) =>
            Object.assign({}, SQL_DASHCARD, dashcard, { card: SQL_CARD }),
          ),
      };
    }

    function getDashcard() {
      return screen.getByTestId("dashcard");
    }

    async function setupSqlDashboard() {
      setupSqlDashcardQueryEndpoint();
      setupSubscriptionsEndpoint([]);
      const dashboard = createMockDashboard({
        id: 1,
        parameters: [RATING_PARAMETER, NUMBER_PARAMETER],
        dashcards: [SQL_DASHCARD],
      });
      await setup({
        dashboard,
        dashboardStore: { updateDashboard: updateSqlDashboard },
      });
    }

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("should keep a number filter value on blur (metabase#31975)", async () => {
      // the table virtualizes its rows, so it needs a size to render them
      mockGetBoundingClientRect({ width: 800, height: 400 });
      await setupSqlDashboard();

      await userEvent.type(getFilterInput("Number"), "95");
      await userEvent.tab();
      await userEvent.type(getFilterInput("Rating"), "3.8");
      await userEvent.tab();

      expect(getFilterInput("Number")).toHaveValue("95");
      expect(getFilterInput("Rating")).toHaveValue("3.8");
      expect(
        await within(getDashcard()).findByText("98.82"),
      ).toBeInTheDocument();
      expect(within(getDashcard()).getByText("4.3")).toBeInTheDocument();
      expect(within(getDashcard()).getByText("95.93")).toBeInTheDocument();
      expect(within(getDashcard()).getByText("4.4")).toBeInTheDocument();

      const body: unknown = JSON.parse(
        String(
          fetchMock.callHistory.lastCall(DASHCARD_QUERY_URL)?.options.body,
        ),
      );
      expect(body).toHaveProperty(
        "parameters",
        expect.arrayContaining([
          expect.objectContaining({
            id: NUMBER_PARAMETER.id,
            type: "number/=",
            value: ["95"],
            target: PRICE_MAPPING.target,
          }),
          expect.objectContaining({
            id: RATING_PARAMETER.id,
            type: "number/=",
            value: ["3.8"],
            target: RATING_MAPPING.target,
          }),
        ]),
      );
    });

    it("should reset the mapping to a number variable when the operator changes from 'Equal to' to another operator", async () => {
      await setupSqlDashboard();

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await userEvent.click(
        within(
          screen.getByTestId("edit-dashboard-parameters-widget-container"),
        ).getByText("Number"),
      );
      const sidebar = await screen.findByTestId("dashboard-parameter-sidebar");
      expect(
        await within(getDashcard()).findByRole("button", { name: /Price/ }),
      ).toBeInTheDocument();
      expect(within(sidebar).getByText("Filter operator")).toBeInTheDocument();

      await userEvent.click(within(sidebar).getByDisplayValue("Equal to"));
      await userEvent.click(
        await screen.findByRole("option", { name: "Between" }),
      );
      expect(
        await within(getDashcard()).findByText(
          "A number variable in this card can only be connected to a number filter with Equal to operator.",
        ),
      ).toBeInTheDocument();
      expect(
        within(getDashcard()).queryByText("Column to filter on"),
      ).not.toBeInTheDocument();

      await userEvent.click(within(sidebar).getByDisplayValue("Between"));
      await userEvent.click(
        await screen.findByRole("option", { name: "Equal to" }),
      );
      expect(
        await within(getDashcard()).findByText("Column to filter on"),
      ).toBeInTheDocument();
      const mappingButton = within(getDashcard()).getByRole("button", {
        name: /Select…/,
      });
      expect(mappingButton).not.toHaveTextContent("Price");

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await screen.findByLabelText("Edit dashboard");

      const putCall = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
        method: "PUT",
      });
      const body: unknown = JSON.parse(String(putCall?.options.body));
      expect(body).toHaveProperty("dashcards", [
        expect.objectContaining({
          id: SQL_DASHCARD.id,
          parameter_mappings: [RATING_MAPPING],
        }),
      ]);
      const filters = screen.getByTestId(
        "dashboard-parameters-widget-container",
      );
      expect(within(filters).getByLabelText("Rating")).toBeInTheDocument();
      expect(
        within(filters).queryByLabelText("Number"),
      ).not.toBeInTheDocument();
    });
  });
  // A filter connected to a SQL question's field filter loses its connection
  // when the question is reverted to a GUI version (metabase#35954)
  describe("filter whose card was reverted from SQL to GUI", () => {
    const SAMPLE_DATABASE = createSampleDatabase();
    const NUMBER_PARAMETER = createMockParameter({
      id: "f8ec7c71",
      name: "Number",
      slug: "number",
      type: "number/=",
      sectionId: "number",
    });
    const REVIEWS_CARD = createMockCard({
      id: 21,
      name: "35954",
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: REVIEWS_ID }, limit: 2 }],
        }),
      ),
    });
    // The mapping the dashcard kept from the SQL version of the card
    const SQL_MAPPING = createMockParameterMapping({
      parameter_id: NUMBER_PARAMETER.id,
      card_id: REVIEWS_CARD.id,
      target: ["dimension", ["template-tag", "RATING"]],
    });
    const REVIEWS_DASHCARD = createMockDashboardCard({
      id: 22,
      dashboard_id: 1,
      card_id: REVIEWS_CARD.id,
      card: REVIEWS_CARD,
      size_x: 16,
      size_y: 8,
      parameter_mappings: [SQL_MAPPING],
    });
    const DASHCARD_QUERY_URL = `path:/api/dashboard/1/dashcard/${REVIEWS_DASHCARD.id}/card/${REVIEWS_CARD.id}/query`;

    const isEqual = (a: unknown, b: unknown) =>
      JSON.stringify(a) === JSON.stringify(b);

    function isNumberArray(value: unknown): value is number[] {
      return (
        Array.isArray(value) && value.every((item) => typeof item === "number")
      );
    }

    function getMappedFieldId(target: unknown) {
      const fieldRef: unknown = Array.isArray(target) ? target[1] : undefined;
      return Array.isArray(fieldRef) && fieldRef[0] === "field"
        ? fieldRef[1]
        : undefined;
    }

    // Like the backend, the card is filtered only when the saved dashcard maps
    // the filter to Product.Price, and the query asks for Price = 3. A mapping
    // to the SQL template tag is ignored.
    function setupRevertedDashboardEndpoints(): DashboardStoreOpts {
      let savedDashcards: DashboardCard[] = [REVIEWS_DASHCARD];
      let lastUsedParamValues: Dashboard["last_used_param_values"] | undefined;
      setupDashcardQueryEndpoints(1, REVIEWS_DASHCARD, (call) => {
        const body = parseRequestBody(call);
        const parameters: unknown[] =
          isObject(body) && Array.isArray(body.parameters)
            ? body.parameters
            : [];
        const parameter = parameters
          .filter(isObject)
          .find(({ id }) => id === NUMBER_PARAMETER.id);
        const value = parameter?.value;
        // Like the backend, the query stores the user's last used value,
        // which the dashboard returns from now on
        lastUsedParamValues = {
          [NUMBER_PARAMETER.id]: isNumberArray(value) ? value : null,
        };
        const isMappedToPrice = savedDashcards.some(
          (dashcard) =>
            dashcard.id === REVIEWS_DASHCARD.id &&
            dashcard.parameter_mappings?.some(
              (mapping) =>
                mapping.parameter_id === NUMBER_PARAMETER.id &&
                getMappedFieldId(mapping.target) === PRODUCTS.PRICE,
            ),
        );
        const isFiltered =
          isMappedToPrice &&
          parameter?.type === "number/=" &&
          isEqual(value, [3]);

        return createMockDataset({
          data: {
            cols: [
              createMockColumn({ name: "REVIEWER", display_name: "Reviewer" }),
              createMockColumn({ name: "RATING", display_name: "Rating" }),
            ],
            rows: isFiltered
              ? [
                  ["kale", 3],
                  ["pete", 3],
                ]
              : [
                  ["christ", 5],
                  ["xavier", 4],
                ],
          },
        });
      });

      return {
        updateDashboard: (storedDashboard, body) => {
          if (!Array.isArray(body.dashcards)) {
            return null;
          }
          const updates: unknown[] = body.dashcards;
          savedDashcards = updates.filter(isObject).map((dashcard) =>
            Object.assign({}, REVIEWS_DASHCARD, dashcard, {
              card: REVIEWS_CARD,
            }),
          );
          return { ...storedDashboard, dashcards: savedDashcards };
        },
        serveDashboard: (storedDashboard) =>
          lastUsedParamValues != null
            ? {
                ...storedDashboard,
                last_used_param_values: lastUsedParamValues,
              }
            : storedDashboard,
      };
    }

    function getDashcard() {
      return screen.getByTestId("dashcard");
    }

    async function expectFilterIsApplied() {
      expect(
        await within(getDashcard()).findByText("kale"),
      ).toBeInTheDocument();
      expect(within(getDashcard()).getByText("pete")).toBeInTheDocument();
      expect(
        within(getDashcard()).queryByText("xavier"),
      ).not.toBeInTheDocument();
    }

    async function expectFilterIsDisconnected() {
      expect(
        await within(getDashcard()).findByText("christ"),
      ).toBeInTheDocument();
      expect(within(getDashcard()).getByText("xavier")).toBeInTheDocument();
      expect(within(getDashcard()).queryByText("kale")).not.toBeInTheDocument();
    }

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("should remove the broken connection and connect the filter to the GUI question", async () => {
      // the table virtualizes its rows, so it needs a size to render them
      mockGetBoundingClientRect({ width: 800, height: 400 });
      const dashboardStore = setupRevertedDashboardEndpoints();
      setupSubscriptionsEndpoint([]);
      // The filter value comes from the URL, as after the drill back from the question
      const { router } = await setup({
        slug: "1?number=3",
        dashboard: {
          id: 1,
          parameters: [NUMBER_PARAMETER],
          dashcards: [REVIEWS_DASHCARD],
        },
        queryMetadata: createMockDashboardQueryMetadata({
          databases: [SAMPLE_DATABASE],
        }),
        dashboardStore,
      });
      await expectFilterIsDisconnected();

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      await userEvent.click(
        within(
          screen.getByTestId("edit-dashboard-parameters-widget-container"),
        ).getByText("Number"),
      );
      expect(
        await within(getDashcard()).findByText("Column to filter on"),
      ).toBeInTheDocument();
      expect(
        within(getDashcard()).getByText("Unknown Field"),
      ).toBeInTheDocument();

      await userEvent.click(
        within(getDashcard()).getByRole("button", { name: "Disconnect" }),
      );
      expect(
        within(getDashcard()).queryByText("Unknown Field"),
      ).not.toBeInTheDocument();
      expect(
        within(getDashcard()).queryByRole("button", { name: "Disconnect" }),
      ).not.toBeInTheDocument();
      await userEvent.click(
        within(getDashcard()).getByRole("button", { name: /Select…/ }),
      );
      // Reviews.Rating is the first option, so a picker that always maps the
      // first option would pass. Product.Price is not.
      const priceOption = await screen.findByRole("option", { name: "Price" });
      await userEvent.click(within(priceOption).getByText("Price"));
      expect(
        await within(getDashcard()).findByRole("button", {
          name: /Product\.Price/,
        }),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await screen.findByLabelText("Edit dashboard");

      const putCall = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
        method: "PUT",
      });
      const body: unknown = JSON.parse(String(putCall?.options.body));
      expect(body).toHaveProperty("dashcards", [
        expect.objectContaining({
          id: REVIEWS_DASHCARD.id,
          parameter_mappings: [
            {
              parameter_id: NUMBER_PARAMETER.id,
              card_id: REVIEWS_CARD.id,
              target: [
                "dimension",
                [
                  "field",
                  PRODUCTS.PRICE,
                  expect.objectContaining({
                    "source-field": REVIEWS.PRODUCT_ID,
                  }),
                ],
                expect.anything(),
              ],
            },
          ],
        }),
      ]);
      await expectFilterIsApplied();
      expect(router.location.search).toBe("?number=3");
      const queryBody: unknown = JSON.parse(
        String(
          fetchMock.callHistory.lastCall(DASHCARD_QUERY_URL)?.options.body,
        ),
      );
      expect(queryBody).toHaveProperty("parameters", [
        expect.objectContaining({
          id: NUMBER_PARAMETER.id,
          type: "number/=",
          value: [3],
        }),
      ]);
    });
  });
  describe("filter settings sidebar", () => {
    const SAMPLE_DATABASE = createSampleDatabase();
    const PEOPLE_CARD = createMockCard({
      id: 11,
      name: "People",
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: PEOPLE_ID }, limit: 5 }],
        }),
      ),
    });
    const ORDERS_CARD = createMockCard({
      id: 12,
      name: "Orders",
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 5 }],
        }),
      ),
    });
    const LOCATION_PARAMETER = createMockParameter({
      id: "5aefc725",
      name: "Location",
      slug: "location",
      type: "string/=",
      sectionId: "location",
    });
    const TEXT_PARAMETER = createMockParameter({
      id: "5aefc726",
      name: "Text",
      slug: "string",
      type: "string/=",
      sectionId: "string",
    });
    // Comes first, so a test that edits Text does not pass when the code
    // edits the first parameter, and stays mapped while Text changes
    const CATEGORY_PARAMETER = createMockParameter({
      id: "5aefc727",
      name: "Category",
      slug: "category",
      type: "string/=",
      sectionId: "string",
    });

    function createDashcard(
      id: number,
      card: typeof PEOPLE_CARD,
      parameter_mappings: DashboardParameterMapping[],
    ) {
      return createMockDashboardCard({
        id,
        dashboard_id: 1,
        card_id: card.id,
        card,
        col: id === 1 ? 0 : 12,
        size_x: 12,
        size_y: 6,
        parameter_mappings,
      });
    }

    function mapping(parameter: Parameter, cardId: number, fieldId: number) {
      return createMockParameterMapping({
        parameter_id: parameter.id,
        card_id: cardId,
        target: ["dimension", ["field", fieldId, null]],
      });
    }

    // Like the backend, the GET after a PUT returns the saved parameters and
    // mappings. The update has no `card`, so the dashcards keep theirs.
    function updateStructuredDashboard(
      storedDashboard: Dashboard,
      body: Record<string, unknown>,
    ): Dashboard | null {
      if (!Array.isArray(body.dashcards) || !Array.isArray(body.parameters)) {
        return null;
      }
      const updates: unknown[] = body.dashcards;
      return Object.assign({}, storedDashboard, {
        parameters: body.parameters,
        dashcards: storedDashboard.dashcards.map((saved) =>
          Object.assign(
            {},
            saved,
            updates.filter(isObject).find(({ id }) => id === saved.id),
          ),
        ),
      });
    }

    async function setupStructuredDashboard({
      parameters,
      dashcards,
    }: {
      parameters: Parameter[];
      dashcards: DashboardCard[];
    }) {
      const dashboard = createMockDashboard({ id: 1, parameters, dashcards });
      dashcards.forEach((dashcard) =>
        setupDashcardQueryEndpoints(1, dashcard, createMockDataset()),
      );
      setupSubscriptionsEndpoint([]);
      await setup({
        dashboard,
        queryMetadata: createMockDashboardQueryMetadata({
          databases: [SAMPLE_DATABASE],
        }),
        dashboardStore: { updateDashboard: updateStructuredDashboard },
      });
    }

    function getDashcards() {
      return screen.getAllByTestId("dashcard");
    }

    function getSidebar() {
      return screen.getByTestId("dashboard-parameter-sidebar");
    }

    function getFilterWidgets() {
      return screen.getByTestId("dashboard-parameters-widget-container");
    }

    async function editFilter(name: string) {
      await userEvent.click(
        within(
          screen.getByTestId("edit-dashboard-parameters-widget-container"),
        ).getByText(name),
      );
      return screen.findByTestId("dashboard-parameter-sidebar");
    }

    // The setting labels are not linked to their inputs, so find a setting by
    // its value. The label, type and operator values differ in these tests.
    function getSettingInput(value: string) {
      return within(getSidebar()).getByDisplayValue(value);
    }

    async function changeSetting(value: string, option: string) {
      await userEvent.click(getSettingInput(value));
      await userEvent.click(
        await screen.findByRole("option", { name: option }),
      );
    }

    async function saveDashboard() {
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await screen.findByLabelText("Edit dashboard");
      const putCall = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
        method: "PUT",
      });
      return JSON.parse(String(putCall?.options.body));
    }

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("should reset the mappings of a filter on 'Disconnect from cards', and keep the mappings of other filters", async () => {
      await setupStructuredDashboard({
        parameters: [LOCATION_PARAMETER, TEXT_PARAMETER],
        dashcards: [
          createDashcard(1, PEOPLE_CARD, [
            mapping(LOCATION_PARAMETER, PEOPLE_CARD.id, PEOPLE.STATE),
            mapping(TEXT_PARAMETER, PEOPLE_CARD.id, PEOPLE.NAME),
          ]),
          createDashcard(2, ORDERS_CARD, [
            mapping(LOCATION_PARAMETER, ORDERS_CARD.id, PEOPLE.CITY),
            mapping(TEXT_PARAMETER, ORDERS_CARD.id, PEOPLE.NAME),
          ]),
        ],
      });

      expect(
        within(getFilterWidgets()).getByLabelText("Location"),
      ).toBeInTheDocument();
      expect(
        within(getFilterWidgets()).getByLabelText("Text"),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      const sidebar = await editFilter("Location");
      const [peopleDashcard, ordersDashcard] = getDashcards();
      expect(
        await within(peopleDashcard).findByRole("button", {
          name: /People\.State/,
        }),
      ).toBeInTheDocument();
      expect(
        within(ordersDashcard).getByRole("button", { name: /User\.City/ }),
      ).toBeInTheDocument();

      await userEvent.click(
        within(sidebar).getByRole("button", { name: "Disconnect from cards" }),
      );
      expect(peopleDashcard).not.toHaveTextContent("People.State");
      expect(ordersDashcard).not.toHaveTextContent("User.City");
      expect(
        within(peopleDashcard).getAllByRole("button", { name: /Select…/ }),
      ).toHaveLength(1);
      expect(
        within(ordersDashcard).getAllByRole("button", { name: /Select…/ }),
      ).toHaveLength(1);

      await editFilter("Text");
      expect(
        await within(peopleDashcard).findByRole("button", {
          name: /People\.Name/,
        }),
      ).toBeInTheDocument();
      expect(
        within(ordersDashcard).getByRole("button", { name: /User\.Name/ }),
      ).toBeInTheDocument();

      const body = await saveDashboard();
      expect(body.dashcards).toEqual([
        expect.objectContaining({
          id: 1,
          parameter_mappings: [
            mapping(TEXT_PARAMETER, PEOPLE_CARD.id, PEOPLE.NAME),
          ],
        }),
        expect.objectContaining({
          id: 2,
          parameter_mappings: [
            mapping(TEXT_PARAMETER, ORDERS_CARD.id, PEOPLE.NAME),
          ],
        }),
      ]);
      expect(
        within(getFilterWidgets()).getByLabelText("Text"),
      ).toBeInTheDocument();
      expect(
        within(getFilterWidgets()).queryByLabelText("Location"),
      ).not.toBeInTheDocument();
    });

    it("should reset the mappings and the default value on a type change, restore the saved operator and mappings for the saved type, and preselect the default operator of each type", async () => {
      const textParameter = {
        ...TEXT_PARAMETER,
        type: "string/does-not-contain",
        default: "value to check default",
      };
      const categoryMapping = mapping(
        CATEGORY_PARAMETER,
        PEOPLE_CARD.id,
        PEOPLE.SOURCE,
      );
      await setupStructuredDashboard({
        parameters: [CATEGORY_PARAMETER, textParameter],
        dashcards: [
          createDashcard(1, PEOPLE_CARD, [
            categoryMapping,
            mapping(textParameter, PEOPLE_CARD.id, PEOPLE.NAME),
          ]),
        ],
      });

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      const sidebar = await editFilter("Text");
      const [dashcard] = getDashcards();
      expect(
        await within(dashcard).findByRole("button", { name: /People\.Name/ }),
      ).toBeInTheDocument();
      expect(getSettingInput("Does not contain")).toBeInTheDocument();
      expect(
        within(sidebar).getByText("value to check default"),
      ).toBeInTheDocument();

      await changeSetting("Text or Category", "Number");
      expect(within(sidebar).getByText("No default")).toBeInTheDocument();
      expect(
        within(sidebar).queryByText("value to check default"),
      ).not.toBeInTheDocument();
      expect(getSettingInput("Equal to")).toBeInTheDocument();
      expect(dashcard).not.toHaveTextContent("People.Name");

      await changeSetting("Number", "Text or Category");
      expect(getSettingInput("Does not contain")).toBeInTheDocument();
      expect(getSettingInput("Text or Category")).toBeInTheDocument();
      expect(within(sidebar).getByLabelText("Label")).toHaveValue("Text");
      expect(
        await within(dashcard).findByRole("button", { name: /People\.Name/ }),
      ).toBeInTheDocument();

      await changeSetting("Text or Category", "Number");
      await changeSetting("Number", "ID");
      expect(getSettingInput("Numeric ID")).toBeInTheDocument();

      await changeSetting("ID", "Date picker");
      expect(getSettingInput("All Options")).toBeInTheDocument();

      await changeSetting("Date picker", "Location");
      expect(getSettingInput("Is")).toBeInTheDocument();

      const body = await saveDashboard();
      expect(body.parameters).toEqual([
        CATEGORY_PARAMETER,
        expect.objectContaining({
          id: TEXT_PARAMETER.id,
          type: "string/=",
          sectionId: "location",
        }),
      ]);
      expect(body.parameters[1]).not.toHaveProperty("default");
      expect(body.dashcards).toEqual([
        expect.objectContaining({
          id: 1,
          parameter_mappings: [categoryMapping],
        }),
      ]);
      expect(
        within(getFilterWidgets()).getByLabelText("Category"),
      ).toBeInTheDocument();
      expect(
        within(getFilterWidgets()).queryByLabelText("Text"),
      ).not.toBeInTheDocument();
    });

    it("should keep the mappings and reset the default value on an operator change", async () => {
      const textParameter = {
        ...TEXT_PARAMETER,
        default: "value to check default",
      };
      const categoryMapping = mapping(
        CATEGORY_PARAMETER,
        PEOPLE_CARD.id,
        PEOPLE.SOURCE,
      );
      const textMapping = mapping(textParameter, PEOPLE_CARD.id, PEOPLE.NAME);
      await setupStructuredDashboard({
        parameters: [CATEGORY_PARAMETER, textParameter],
        dashcards: [
          createDashcard(1, PEOPLE_CARD, [categoryMapping, textMapping]),
        ],
      });

      await userEvent.click(screen.getByLabelText("Edit dashboard"));
      const sidebar = await editFilter("Text");
      const [dashcard] = getDashcards();
      expect(
        within(sidebar).getByText("value to check default"),
      ).toBeInTheDocument();
      expect(
        await within(dashcard).findByRole("button", { name: /People\.Name/ }),
      ).toBeInTheDocument();

      await changeSetting("Is", "Contains");
      expect(within(sidebar).getByText("No default")).toBeInTheDocument();
      expect(
        within(sidebar).queryByText("value to check default"),
      ).not.toBeInTheDocument();
      expect(
        within(dashcard).getByRole("button", { name: /People\.Name/ }),
      ).toBeInTheDocument();

      const body = await saveDashboard();
      expect(body.parameters).toEqual([
        CATEGORY_PARAMETER,
        expect.objectContaining({
          id: TEXT_PARAMETER.id,
          type: "string/contains",
          sectionId: "string",
        }),
      ]);
      expect(body.parameters[1]).not.toHaveProperty("default");
      expect(body.dashcards).toEqual([
        expect.objectContaining({
          id: 1,
          parameter_mappings: [categoryMapping, textMapping],
        }),
      ]);
      expect(
        within(getFilterWidgets()).getByLabelText("Text"),
      ).toBeInTheDocument();
    });
  });
});
