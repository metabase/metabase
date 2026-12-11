import type * as DndKitCore from "@dnd-kit/core";
import type { DragEndEvent, UniqueIdentifier } from "@dnd-kit/core";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardsEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpointWithError,
  setupCollectionTreeItemsEndpoints,
  setupCollectionsEndpoints,
  setupCreateCollectionEndpoint,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
  setupSettingEndpoint,
  setupStatefulBookmarksEndpoints,
  setupUnauthorizedCardEndpoints,
  setupUnauthorizedCollectionEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockDashboardState,
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { dayjs } from "metabase/dayjs";
import { reinitialize } from "metabase/plugins";
import type { DashboardState } from "metabase/redux/store";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as iframeUtils from "metabase/utils/iframe";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import type {
  Bookmark,
  Card,
  Collection,
  CollectionId,
  Dashboard,
  DashboardId,
  ModelResult,
  User,
} from "metabase-types/api";
import {
  createMockBookmark,
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDatabase,
  createMockModelResult,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { MainNavbar } from "./MainNavbar";

const mockDndContext: {
  onDragEnd?: (event: DragEndEvent) => void;
} = {};

// jsdom has no layout, so dnd-kit can't work out where a pointer drag ends.
// Keep the real DndContext, and let the tests drop a bookmark over another one.
jest.mock("@dnd-kit/core", () => {
  const actual = jest.requireActual<typeof DndKitCore>("@dnd-kit/core");
  return {
    ...actual,
    DndContext: (props: ComponentProps<typeof actual.DndContext>) => {
      mockDndContext.onDragEnd = props.onDragEnd;
      return <actual.DndContext {...props} />;
    },
  };
});

const EMPTY_RECT = {
  width: 0,
  height: 0,
  top: 0,
  left: 0,
  right: 0,
  bottom: 0,
};

const createDragEndEvent = (
  activeId: UniqueIdentifier,
  overId: UniqueIdentifier,
): DragEndEvent => ({
  activatorEvent: new Event("pointerdown"),
  active: {
    id: activeId,
    data: { current: undefined },
    rect: { current: { initial: null, translated: null } },
  },
  over: {
    id: overId,
    rect: EMPTY_RECT,
    disabled: false,
    data: { current: undefined },
  },
  collisions: null,
  delta: { x: 0, y: 0 },
});

const dropBookmarkOver = async (active: Bookmark, over: Bookmark) => {
  await act(async () => {
    mockDndContext.onDragEnd?.(createDragEndEvent(active.id, over.id));
  });
};

const createCardBookmark = (id: number, name: string) =>
  createMockBookmark({
    id: `card-${id}`,
    type: "card",
    item_id: id,
    name,
  });

const getBookmarksSection = () =>
  screen.getByRole("section", { name: "Bookmarks" });

const getBookmarkNames = () =>
  within(getBookmarksSection())
    .getAllByRole("listitem")
    .map((item) => item.textContent);

const getReorderRequests = () =>
  fetchMock.callHistory
    .calls("path:/api/bookmark/ordering", { method: "PUT" })
    .map(({ options }): unknown => JSON.parse(String(options.body)));

type SetupOpts = {
  pathname?: string;
  route?: string;
  user?: User | null;
  hasDataAccess?: boolean;
  withAdditionalDatabase?: boolean;
  isUploadEnabled?: boolean;
  openQuestionCard?: Card;
  bookmarks?: Bookmark[];
  openDashboard?: Dashboard;
  models?: ModelResult[];
  canCurateRootCollection?: boolean;
  instanceCreationDate?: string;
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  hasDWHAttached?: boolean;
  isEmbeddingIframe?: boolean;
  hasWhitelabelToken?: boolean;
  hasEmbeddingFeature?: boolean;
  applicationName?: string;
  activeUsersCount?: number;
  trashCollection?: Collection;
  extraCollections?: Collection[];
  /** Top-level collections of the tree, with their descendants in `children` */
  collections?: Collection[];
  failingCollectionIds?: CollectionId[];
  isRemoteSyncEnabled?: boolean;
  isRemoteSyncMarkOfficial?: boolean;
};

const PERSONAL_COLLECTION_BASE = createMockCollection({
  id: 1,
  name: "John Doe Personal Collection",
  originalName: "John's Personal Collection",
});

const NESTED_COLLECTION = createMockCollection({
  id: 3,
  name: "Nested collection",
  location: "/2/",
  parent_id: 2,
});

const TEST_COLLECTION = createMockCollection({
  id: 2,
  name: "Test collection",
  children: [NESTED_COLLECTION],
});

function flattenCollections(collections: Collection[]): Collection[] {
  return collections.flatMap((collection) => [
    collection,
    ...flattenCollections(collection.children ?? []),
  ]);
}

function withEffectiveLocation(collection: Collection): Collection {
  return {
    ...collection,
    effective_location:
      collection.effective_location ?? collection.location ?? undefined,
  };
}

async function waitForNavbarRequestsToSettle() {
  const callCount = fetchMock.callHistory.calls().length;
  await waitForRequestsToSettle();
  if (fetchMock.callHistory.calls().length > callCount) {
    await waitForNavbarRequestsToSettle();
  }
}

async function setup({
  pathname = "/",
  route = pathname,
  user = createMockUser(),
  activeUsersCount = 2,
  hasDataAccess = true,
  openDashboard,
  openQuestionCard,
  bookmarks = [],
  models = [],
  isUploadEnabled = false,
  withAdditionalDatabase = true,
  canCurateRootCollection = false,
  instanceCreationDate = dayjs().toISOString(),
  enterprisePlugins,
  hasDWHAttached = false,
  isEmbeddingIframe,
  hasWhitelabelToken,
  hasEmbeddingFeature,
  applicationName = "Metabase",
  trashCollection,
  extraCollections = [],
  collections: topLevelCollections = [TEST_COLLECTION],
  failingCollectionIds = [],
  isRemoteSyncEnabled = false,
  isRemoteSyncMarkOfficial = false,
}: SetupOpts = {}) {
  if (isEmbeddingIframe) {
    jest.spyOn(iframeUtils, "isWithinIframe").mockReturnValue(true);
  }

  const SAMPLE_DATABASE = createMockDatabase({
    id: 1,
    name: "Sample Database",
    is_sample: true,
    can_upload: user?.is_superuser || (isUploadEnabled && hasDataAccess),
  });

  const USER_DATABASE = createMockDatabase({
    id: 2,
    name: "User Database",
    is_sample: false,
  });

  const databases = [];

  if (hasDataAccess) {
    databases.push(SAMPLE_DATABASE);

    if (withAdditionalDatabase) {
      databases.push(USER_DATABASE);
    }
  }
  const OUR_ANALYTICS = createMockCollection({
    ...ROOT_COLLECTION,
    can_write: user?.is_superuser || canCurateRootCollection,
  });

  const collections = [...topLevelCollections];

  const personalCollection = user
    ? createMockCollection({
        ...PERSONAL_COLLECTION_BASE,
        personal_owner_id: user.id,
      })
    : null;

  if (personalCollection && user) {
    user.personal_collection_id = 1;
    collections.push(personalCollection);
  }

  setupCollectionsEndpoints({
    collections,
    rootCollection: OUR_ANALYTICS,
    trashCollection,
    currentUserId: user?.id,
  });
  setupCollectionByIdEndpoint({
    collections: [
      PERSONAL_COLLECTION_BASE,
      ...flattenCollections(topLevelCollections),
      ...extraCollections,
    ].map(withEffectiveLocation),
  });
  failingCollectionIds.forEach((collectionId) =>
    setupCollectionItemsEndpointWithError({ collectionId }),
  );
  setupCollectionTreeItemsEndpoints(collections);
  setupDatabasesEndpoints(databases);
  setupSearchEndpoints(models);

  setupSettingEndpoint({
    settingKey: "version-info",
    settingValue: {},
  });

  setupStatefulBookmarksEndpoints(bookmarks);

  if (openQuestionCard) {
    setupCardsEndpoints([openQuestionCard]);
  }

  let dashboardId: DashboardId | null = null;
  const dashboardsForState: DashboardState["dashboards"] = {};
  if (openDashboard) {
    dashboardId = openDashboard.id;
    dashboardsForState[openDashboard.id] = {
      ...openDashboard,
      dashcards: openDashboard.dashcards.map((c) => c.id),
    };
  }

  const storeInitialState = createMockState({
    currentUser: user,
    dashboard: createMockDashboardState({
      dashboardId,
      dashboards: dashboardsForState,
    }),
    qb: createMockQueryBuilderState({ card: openQuestionCard }),
    settings: mockSettings({
      "application-name": applicationName,
      "uploads-settings": {
        db_id: hasDWHAttached || isUploadEnabled ? SAMPLE_DATABASE.id : null,
        schema_name: null,
        table_prefix: null,
      },
      "instance-creation": instanceCreationDate,
      "token-features": createMockTokenFeatures({
        attached_dwh: hasDWHAttached,
        hosting: true,
        upload_management: true,
        whitelabel: hasWhitelabelToken,
        embedding: hasEmbeddingFeature,
        library: enterprisePlugins?.includes("library"),
        remote_sync: enterprisePlugins?.includes("remote_sync"),
      }),
      "git-sync-enabled": isRemoteSyncEnabled,
      "git-sync-mark-official": isRemoteSyncMarkOfficial,
      "show-google-sheets-integration": true,
      "active-users-count": activeUsersCount,
    }),
  });

  if (enterprisePlugins) {
    enterprisePlugins.forEach((plugin) => {
      setupEnterpriseOnlyPlugin(plugin);
    });
  }

  const { router } = renderWithProviders(
    <Route path={route} element={<MainNavbar />} />,
    {
      storeInitialState,
      initialRoute: pathname,
      withRouter: true,
      withDND: true,
    },
  );

  await waitForLoaderToBeRemoved();
  await waitForLoaderToBeRemoved(); // tests will fail without the 2nd call
  await waitForNavbarRequestsToSettle();

  return { router };
}

async function setupCollectionPage({
  pathname = "/",
  route = "/collection/:slug",
}: Pick<SetupOpts, "pathname" | "route"> = {}) {
  await setup({ pathname, route });

  const rootCollectionElements = {
    link: screen.getByRole("link", { name: /Our analytics/i }),
    listItem: screen.getByRole("treeitem", { name: /Our analytics/i }),
  };

  const personalCollectionElements = {
    link: screen.getByRole("link", { name: /Your personal collection/i }),
    listItem: screen.getByRole("treeitem", {
      name: /Your personal collection/i,
    }),
  };

  const regularCollectionElements = {
    link: screen.getByRole("link", { name: /Test collection/i }),
    listItem: screen.getByRole("treeitem", { name: /Test collection/i }),
  };

  return {
    rootCollectionElements,
    personalCollectionElements,
    regularCollectionElements,
  };
}

const LIBRARY_DATA_COLLECTION = createMockCollection({
  id: 21,
  name: "Data",
  type: "library-data",
  is_library_root: true,
  location: "/20/",
  here: ["table"],
});

const LIBRARY_COLLECTION = createMockCollection({
  id: 20,
  name: "Library",
  type: "library",
  is_library_root: true,
  location: "/",
  below: ["table"],
  children: [LIBRARY_DATA_COLLECTION],
});

const METRICS_COLLECTION = createMockCollection({
  id: 21,
  name: "Metrics",
  type: "library-metrics",
  location: "/20/",
  is_remote_synced: true,
  here: ["metric"],
});

const SYNCED_LIBRARY_COLLECTION = createMockCollection({
  id: 20,
  name: "Library",
  type: "library",
  location: "/",
  is_remote_synced: true,
  here: ["collection"],
  below: ["metric"],
  children: [METRICS_COLLECTION],
});

const SYNCED_COLLECTION = createMockCollection({
  id: 30,
  name: "Synced reports",
  location: "/",
  is_remote_synced: true,
});

type SetupRemoteSyncOpts = {
  isRemoteSyncEnabled: boolean;
  isRemoteSyncMarkOfficial?: boolean;
  libraryCollection?: Collection;
};

function setupRemoteSync({
  isRemoteSyncEnabled,
  isRemoteSyncMarkOfficial = true,
  libraryCollection = SYNCED_LIBRARY_COLLECTION,
}: SetupRemoteSyncOpts) {
  return setup({
    enterprisePlugins: ["library", "remote_sync"],
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
    collections: [TEST_COLLECTION, SYNCED_COLLECTION, libraryCollection],
  });
}

function setupWhitelabelled(opts: SetupOpts) {
  return setup({
    hasWhitelabelToken: true,
    enterprisePlugins: ["whitelabel"],
    ...opts,
  });
}

describe("MainNavbar", () => {
  afterEach(() => {
    jest.restoreAllMocks();
    reinitialize();
  });

  describe("homepage link", () => {
    it("should render", async () => {
      await setup();
      const link = screen.getByRole("link", { name: /Home/i });
      expect(link).toBeInTheDocument();
      expect(link).toHaveAttribute("href", "/");
    });

    it("should be highlighted if selected", async () => {
      await setup({ pathname: "/" });
      const link = screen.getByRole("listitem", { name: /Home/i });
      expect(link).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("Getting Started section", () => {
    it("should render if the instance has the `whitelabel` token feature but didn't change the application name", async () => {
      await setupWhitelabelled({
        user: createMockUser({ is_superuser: true }),
        applicationName: "Metabase",
      });
      const section = screen.getByRole("tab", {
        name: /^Getting Started/i,
      });
      expect(section).toBeInTheDocument();
    });

    it("should not render if the instance application name has changed", async () => {
      await setupWhitelabelled({
        user: createMockUser({ is_superuser: true }),
        applicationName: "FooBar, Inc.",
      });
      const section = screen.queryByRole("tab", {
        name: /^Getting Started/i,
      });
      expect(section).not.toBeInTheDocument();
    });

    it("should not render if the instance was created more than 30 days ago", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        instanceCreationDate: dayjs().subtract(31, "days").toISOString(),
      });
      const section = screen.queryByRole("tab", {
        name: /^Getting Started/i,
      });
      const onboardingLink = screen.queryByRole("link", {
        name: /How to use Metabase/i,
      });

      expect(section).not.toBeInTheDocument();
      expect(onboardingLink).not.toBeInTheDocument();
    });

    it("should render if the instance was created less than 30 days ago", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        instanceCreationDate: dayjs().subtract(14, "days").toISOString(),
      });
      const section = screen.getByRole("tab", {
        name: /^Getting Started/i,
      });
      const onboardingLink = within(section).getByRole("link", {
        name: /How to use Metabase/i,
      });

      expect(section).toBeInTheDocument();
      expect(onboardingLink).toBeInTheDocument();
      expect(onboardingLink).toHaveAttribute("href", "/getting-started");
    });

    it("should not render if the instance is inside embedding iframe", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        isEmbeddingIframe: true,
      });
      const section = screen.queryByRole("tab", {
        name: /^Getting Started/i,
      });
      const onboardingLink = screen.queryByRole("link", {
        name: /How to use Metabase/i,
      });

      expect(section).not.toBeInTheDocument();
      expect(onboardingLink).not.toBeInTheDocument();
    });

    it.each(["admin", "non-admin"])("should render for %s", async (user) => {
      await setup({ user: createMockUser({ is_superuser: user === "admin" }) });
      const section = screen.getByRole("tab", {
        name: /^Getting Started/i,
      });
      expect(section).toBeInTheDocument();
    });

    it("should be expanded initially but collapsible", async () => {
      await setup({ user: createMockUser({ is_superuser: true }) });
      const sectionTitle = screen.getByRole("heading", {
        name: /Getting Started/i,
      });

      expect(sectionTitle).toBeInTheDocument();
      expect(screen.getByText(/How to use Metabase/i)).toBeInTheDocument();

      await userEvent.click(sectionTitle);
      expect(sectionTitle).toBeInTheDocument();
      expect(
        screen.queryByText(/How to use Metabase/i),
      ).not.toBeInTheDocument();
    });

    it("'How to use Metabase' link should be highlighted if selected", async () => {
      await setup({
        pathname: "/getting-started",
        user: createMockUser({ is_superuser: true }),
      });
      const link = screen.getByRole("listitem", {
        name: /How to use Metabase/i,
      });
      expect(link).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("browse databases link", () => {
    it("should render", async () => {
      await setup();
      const listItem = screen.getByRole("listitem", {
        name: /Browse databases/i,
      });
      const link = within(listItem).getByRole("link");
      expect(link).toBeInTheDocument();
      expect(link).toHaveAttribute("href", "/browse/databases");
    });

    it("should not render when a user has no data access", async () => {
      await setup({ hasDataAccess: false });
      expect(
        screen.queryByRole("listitem", { name: /Browse databases/i }),
      ).not.toBeInTheDocument();
    });

    it("should be highlighted if selected", async () => {
      await setup({ pathname: "/browse/databases" });
      const listItem = screen.getByRole("listitem", {
        name: /Browse databases/i,
      });
      expect(listItem).toHaveAttribute("aria-selected", "true");
    });

    it("should be highlighted if child route selected", async () => {
      await setup({ pathname: "/browse/databases/1" });
      const listItem = screen.getByRole("listitem", {
        name: /Browse databases/i,
      });
      expect(listItem).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("browse models link", () => {
    it("should render when there are models", async () => {
      await setup({ models: [createMockModelResult()] });
      const listItem = await screen.findByRole("listitem", {
        name: /Browse models/i,
      });
      const link = await within(listItem).findByRole("link");
      expect(link).toBeInTheDocument();
      expect(link).toHaveAttribute("href", "/browse/models");
    });

    it("should render when there are no models", async () => {
      await setup({ models: [] });
      expect(
        screen.getByRole("listitem", { name: /Browse models/i }),
      ).toBeInTheDocument();
    });

    it("should be highlighted if selected", async () => {
      await setup({
        models: [createMockModelResult()],
        pathname: "/browse/models",
      });
      const listItem = await screen.findByRole("listitem", {
        name: /Browse models/i,
      });
      expect(listItem).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("bookmarks", () => {
    it("removes a bookmark from its sidebar item", async () => {
      const bookmark = createMockBookmark({
        id: "collection-1",
        type: "collection",
        item_id: 1,
        name: "Bookmarked collection",
      });
      await setup({ bookmarks: [bookmark] });

      await userEvent.click(
        within(getBookmarksSection()).getByRole("button", {
          name: "Remove bookmark",
        }),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("section", { name: "Bookmarks" }),
        ).not.toBeInTheDocument(),
      );
      expect(
        fetchMock.callHistory.calls("path:/api/bookmark/collection/1", {
          method: "DELETE",
        }),
      ).toHaveLength(1);
    });

    it("hides and shows the bookmark list", async () => {
      setupUpdateSettingEndpoint();
      await setup({ bookmarks: [createCardBookmark(1, "Orders")] });

      const header = within(getBookmarksSection()).getByRole("button", {
        name: /Bookmarks/,
      });

      await userEvent.click(header);
      expect(
        within(getBookmarksSection()).queryByRole("link", { name: /Orders/ }),
      ).not.toBeInTheDocument();

      await userEvent.click(header);
      expect(
        within(getBookmarksSection()).getByRole("link", { name: /Orders/ }),
      ).toBeInTheDocument();

      // The expanded state is saved as a debounced user setting
      await waitFor(() =>
        expect(
          fetchMock.callHistory
            .calls("path:/api/setting/expand-bookmarks-in-nav")
            .map(({ options }): unknown => JSON.parse(String(options.body))),
        ).toContainEqual({ value: true }),
      );
    });

    it("reorders bookmarks with drag and drop", async () => {
      const question1 = createCardBookmark(1, "Question 1");
      const question2 = createCardBookmark(2, "Question 2");
      const question3 = createCardBookmark(3, "Question 3");
      await setup({ bookmarks: [question3, question2, question1] });

      expect(getBookmarkNames()).toEqual([
        "Question 3",
        "Question 2",
        "Question 1",
      ]);

      await dropBookmarkOver(question1, question3);

      await waitFor(() =>
        expect(getBookmarkNames()).toEqual([
          "Question 1",
          "Question 3",
          "Question 2",
        ]),
      );
      expect(getReorderRequests()).toEqual([
        {
          orderings: [
            { type: "card", item_id: 1 },
            { type: "card", item_id: 3 },
            { type: "card", item_id: 2 },
          ],
        },
      ]);

      await dropBookmarkOver(question3, question2);

      await waitFor(() =>
        expect(getBookmarkNames()).toEqual([
          "Question 1",
          "Question 2",
          "Question 3",
        ]),
      );
      expect(getReorderRequests()).toHaveLength(2);
    });

    it("restores the bookmark order when saving it fails", async () => {
      const orders = createCardBookmark(1, "Orders");
      const ordersCount = createCardBookmark(2, "Orders, Count");
      await setup({ bookmarks: [ordersCount, orders] });
      const response = defer<number>();
      fetchMock.modifyRoute("bookmark-ordering", {
        response: () => response.promise,
      });

      await dropBookmarkOver(ordersCount, orders);

      await waitFor(() =>
        expect(getBookmarkNames()).toEqual(["Orders", "Orders, Count"]),
      );

      await act(async () => response.resolve(500));

      await waitFor(() =>
        expect(getBookmarkNames()).toEqual(["Orders, Count", "Orders"]),
      );
    });

    it.each([
      { route: "/metric/:cardId", pathname: "/metric/9-revenue" },
      {
        route: "/metric/:cardId/query",
        pathname: "/metric/9-revenue/query",
      },
    ])(
      "highlights a metric bookmark on $pathname",
      async ({ route, pathname }) => {
        const card = createMockCard({ id: 9, name: "Revenue", type: "metric" });
        const bookmark = createMockBookmark({
          id: "card-9",
          item_id: card.id,
          type: "card",
          card_type: "metric",
          name: card.name,
        });

        await setup({
          bookmarks: [bookmark],
          openQuestionCard: card,
          route,
          pathname,
        });

        expect(
          screen.getByRole("listitem", { name: "Revenue" }),
        ).toHaveAttribute("aria-selected", "true");
      },
    );

    it("highlights a question bookmark on the question page", async () => {
      const card = createMockCard({ id: 37, name: "Question" });
      const bookmark = createMockBookmark({
        id: "card-37",
        item_id: card.id,
        type: "card",
        card_type: "question",
        name: card.name,
      });

      await setup({
        bookmarks: [bookmark],
        openQuestionCard: card,
        route: "/question/:slug",
        pathname: "/question/37-question",
      });

      expect(
        screen.getByRole("listitem", { name: "Question" }),
      ).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("collection tree", () => {
    it("should show collections", async () => {
      const {
        rootCollectionElements,
        personalCollectionElements,
        regularCollectionElements,
      } = await setupCollectionPage({ pathname: "/", route: "/" });

      expect(rootCollectionElements.link).toBeInTheDocument();
      expect(rootCollectionElements.link).toHaveAttribute(
        "href",
        Urls.collection(ROOT_COLLECTION),
      );
      expect(personalCollectionElements.link).toBeInTheDocument();
      expect(personalCollectionElements.link).toHaveAttribute(
        "href",
        Urls.collection(PERSONAL_COLLECTION_BASE),
      );
      expect(regularCollectionElements.link).toBeInTheDocument();
      expect(regularCollectionElements.link).toHaveAttribute(
        "href",
        Urls.collection(TEST_COLLECTION),
      );
    });

    it("should not highlight collections when not selected", async () => {
      const {
        rootCollectionElements,
        personalCollectionElements,
        regularCollectionElements,
      } = await setupCollectionPage({ pathname: "/", route: "/" });

      expect(rootCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(personalCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight regular collection if selected", async () => {
      const {
        rootCollectionElements,
        personalCollectionElements,
        regularCollectionElements,
      } = await setupCollectionPage({
        pathname: Urls.collection(TEST_COLLECTION),
      });

      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(rootCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(personalCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight root if selected", async () => {
      const {
        rootCollectionElements,
        personalCollectionElements,
        regularCollectionElements,
      } = await setupCollectionPage({
        pathname: Urls.collection(ROOT_COLLECTION),
      });

      expect(rootCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(personalCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight personal collection if selected", async () => {
      const {
        rootCollectionElements,
        personalCollectionElements,
        regularCollectionElements,
      } = await setupCollectionPage({
        pathname: Urls.collection(PERSONAL_COLLECTION_BASE),
      });

      expect(personalCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(rootCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight question's collection if selected", async () => {
      const card = createMockCard({
        collection_id: Number(TEST_COLLECTION.id),
      });
      await setup({
        openQuestionCard: card,
        route: "/question/:slug",
        pathname: `/question/${card.id}`,
      });

      expect(
        screen.getByRole("treeitem", { name: /Test collection/i }),
      ).toHaveAttribute("aria-selected", "true");
      expect(
        screen.getByRole("treeitem", { name: /Our analytics/i }),
      ).toHaveAttribute("aria-selected", "false");
    });

    it("should highlight dashboard's collection if selected", async () => {
      const dashboard = createMockDashboard({
        collection_id: Number(TEST_COLLECTION.id),
      });
      await setup({
        openDashboard: dashboard,
        route: "/dashboard/:slug",
        pathname: `/dashboard/${dashboard.id}`,
      });

      expect(
        screen.getByRole("treeitem", { name: /Test collection/i }),
      ).toHaveAttribute("aria-selected", "true");
      expect(
        screen.getByRole("treeitem", { name: /Our analytics/i }),
      ).toHaveAttribute("aria-selected", "false");
    });

    it("should highlight model's collection when on model detail page", async () => {
      const model = createMockCard({
        collection_id: Number(TEST_COLLECTION.id),
        type: "model",
      });
      await setup({
        route: "/model/:slug/detail",
        pathname: `/model/${model.id}/detail`,
        openQuestionCard: model,
      });

      expect(
        screen.getByRole("treeitem", { name: /Test collection/i }),
      ).toHaveAttribute("aria-selected", "true");
      expect(
        screen.getByRole("treeitem", { name: /Our analytics/i }),
      ).toHaveAttribute("aria-selected", "false");

      expect(
        screen.getByRole("button", { name: "Create a new collection" }),
      ).toBeInTheDocument();
    });

    it("should not display the new collection button if a user has no write permissions", async () => {
      await setup({
        user: createMockUser({ can_write_any_collection: false }),
      });

      expect(
        await screen.findByRole("treeitem", { name: /Our analytics/i }),
      ).toBeInTheDocument();

      expect(
        screen.queryByRole("button", { name: "Create a new collection" }),
      ).not.toBeInTheDocument();
    });

    it("should create a collection in the personal collection for a user without collection access", async () => {
      // Registered before `setup` so it wins: the API 403s the root collection
      // for a user without any collection access.
      setupUnauthorizedCollectionEndpoints(
        createMockCollection(ROOT_COLLECTION),
        { canListItems: true },
      );
      setupCreateCollectionEndpoint(
        createMockCollection({ id: 42, name: "Foo" }),
      );
      const { router } = await setup({
        route: "*",
        canCurateRootCollection: false,
      });

      const button = screen.getByRole("button", {
        name: "Create a new collection",
      });
      expect(button).toBeInTheDocument();
      await userEvent.click(button);

      const modal = await screen.findByTestId("new-collection-modal");
      await userEvent.type(within(modal).getByLabelText("Name"), "Foo");
      await waitFor(() =>
        expect(
          within(modal).getByTestId("collection-picker-button"),
        ).toHaveTextContent(PERSONAL_COLLECTION_BASE.name),
      );
      await userEvent.click(
        within(modal).getByRole("button", { name: "Create" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/collection/42-foo"),
      );
      const request = fetchMock.callHistory.lastCall("create-collection");
      expect(
        await new Request(request?.url ?? "", request?.options).json(),
      ).toMatchObject({
        name: "Foo",
        parent_id: PERSONAL_COLLECTION_BASE.id,
      });
    });

    it("should move focus through the new collection modal with Tab (#83338)", async () => {
      await setup();

      await userEvent.click(
        screen.getByRole("button", { name: "Create a new collection" }),
      );

      const modal = await screen.findByRole("dialog", {
        name: "New collection",
      });
      await waitFor(() => {
        expect(within(modal).getByLabelText("Name")).toHaveFocus();
      });

      await userEvent.tab();
      expect(within(modal).getByLabelText("Description")).toHaveFocus();
    });

    it("should toggle active collection on click", async () => {
      const { regularCollectionElements } = await setupCollectionPage({
        pathname: Urls.collection(TEST_COLLECTION),
        route: "/collection/:slug",
      });

      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(
        screen.getByRole("treeitem", { name: /Nested collection/i }),
      ).toBeInTheDocument();

      await userEvent.click(regularCollectionElements.listItem);
      expect(
        screen.queryByRole("treeitem", { name: /Nested collection/i }),
      ).not.toBeInTheDocument();

      await userEvent.click(regularCollectionElements.listItem);
      expect(
        screen.getByRole("treeitem", { name: /Nested collection/i }),
      ).toBeInTheDocument();
    });

    it("should not toggle inactive collection on click", async () => {
      const { regularCollectionElements } = await setupCollectionPage({
        pathname: Urls.collection(NESTED_COLLECTION),
        route: "/collection/:slug",
      });

      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(
        screen.getByRole("treeitem", { name: /Nested collection/i }),
      ).toBeInTheDocument();

      await userEvent.click(regularCollectionElements.listItem);
      expect(
        screen.getByRole("treeitem", { name: /Nested collection/i }),
      ).toBeInTheDocument();
    });

    it("should toggle inactive collection via the chevron button", async () => {
      const { regularCollectionElements } = await setupCollectionPage({
        pathname: Urls.collection(PERSONAL_COLLECTION_BASE),
        route: "/collection/:slug",
      });

      expect(regularCollectionElements.listItem).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(
        screen.queryByRole("treeitem", { name: /Nested collection/i }),
      ).not.toBeInTheDocument();

      const chevron = within(regularCollectionElements.listItem).getByRole(
        "button",
      );
      await userEvent.click(chevron);
      expect(
        screen.getByRole("treeitem", { name: /Nested collection/i }),
      ).toBeInTheDocument();
    });
  });

  describe("collection tree expansion", () => {
    it("should keep subcollections expanded after parent collection is collapsed and expanded", async () => {
      const deepCollection = createMockCollection({
        id: 4,
        name: "Deep collection",
        location: "/2/3/",
      });
      await setup({
        collections: [
          createMockCollection({
            ...TEST_COLLECTION,
            children: [{ ...NESTED_COLLECTION, children: [deepCollection] }],
          }),
        ],
      });
      const toggle = async (name: string) =>
        userEvent.click(
          within(await screen.findByRole("treeitem", { name })).getByRole(
            "button",
          ),
        );

      await toggle(TEST_COLLECTION.name);
      await toggle(NESTED_COLLECTION.name);
      expect(
        await screen.findByRole("treeitem", { name: deepCollection.name }),
      ).toBeInTheDocument();

      await toggle(TEST_COLLECTION.name);
      expect(
        screen.queryByRole("treeitem", { name: deepCollection.name }),
      ).not.toBeInTheDocument();

      await toggle(TEST_COLLECTION.name);
      expect(
        await screen.findByRole("treeitem", { name: deepCollection.name }),
      ).toBeInTheDocument();
    });
  });

  describe("route selection", () => {
    it("should keep navbar with nothing selected when open question cannot be loaded", async () => {
      const card = createMockCard({
        collection_id: Number(TEST_COLLECTION.id),
      });
      setupUnauthorizedCardEndpoints(card);
      await setup({
        route: "/question/:slug",
        pathname: `/question/${card.id}`,
      });

      expect(screen.queryByText("An error occurred")).not.toBeInTheDocument();
      expect(
        screen.getByRole("treeitem", { name: /Test collection/i }),
      ).toHaveAttribute("aria-selected", "false");
    });

    it("should keep navbar on screen while next page's selection loads", async () => {
      const { router } = await setup({
        route: "/collection/:slug",
        pathname: "/collection/root",
      });

      await act(async () => {
        await router?.navigate(Urls.collection(TEST_COLLECTION));
      });

      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
      expect(
        await screen.findByRole("treeitem", { name: /Test collection/i }),
      ).toHaveAttribute("aria-selected", "true");
    });
  });

  describe("collection tree errors", () => {
    it("should show warning with error message when child collections fail to load", async () => {
      await setup({ failingCollectionIds: [TEST_COLLECTION.id] });

      await userEvent.click(
        within(
          screen.getByRole("treeitem", { name: TEST_COLLECTION.name }),
        ).getByRole("button"),
      );
      await userEvent.hover(await screen.findByLabelText("warning icon"));

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Something went wrong",
      );
    });

    it("should show collections without root collection when user cannot read it", async () => {
      setupUnauthorizedCollectionEndpoints(
        createMockCollection(ROOT_COLLECTION),
        { canListItems: true },
      );
      await setup();

      expect(
        await screen.findByRole("treeitem", { name: TEST_COLLECTION.name }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("treeitem", { name: /Our analytics/i }),
      ).not.toBeInTheDocument();
      expect(screen.queryByText("An error occurred")).not.toBeInTheDocument();
    });
  });

  describe("trash", () => {
    const TRASH_COLLECTION = createMockCollection({
      id: 20000000,
      name: "Trash",
      type: "trash",
      // The trash link must not become expandable, even if the API returns
      // children for it.
      children: [
        createMockCollection({ id: 30, name: "Trashed child", archived: true }),
      ],
    });

    const TRASHED_COLLECTION = createMockCollection({
      id: 5,
      name: "Trashed collection",
      archived: true,
    });

    const getTrashItem = () => screen.getByRole("treeitem", { name: /Trash/i });
    const getRegularCollectionItem = () =>
      screen.getByRole("treeitem", { name: /Test collection/i });

    it("should show the trash as the last collection link, without an expand toggle", async () => {
      await setup({ trashCollection: TRASH_COLLECTION });

      const collectionLinks = screen.getAllByTestId(
        "sidebar-collection-link-root",
      );
      const trashLink = collectionLinks.at(-1);
      expect(trashLink).toHaveTextContent("Trash");
      expect(collectionLinks.at(0)).not.toHaveTextContent("Trash");
      expect(
        within(checkNotNull(trashLink)).getByLabelText("chevronright icon"),
      ).not.toBeVisible();
      expect(screen.queryByText("Trashed child")).not.toBeInTheDocument();
    });

    it("should highlight the trash when viewing the trash", async () => {
      await setup({
        trashCollection: TRASH_COLLECTION,
        route: "/trash",
        pathname: "/trash",
      });

      expect(getTrashItem()).toHaveAttribute("aria-selected", "true");
      expect(
        screen.getByRole("treeitem", { name: /Our analytics/i }),
      ).toHaveAttribute("aria-selected", "false");
    });

    it("should highlight the trash when viewing a trashed collection", async () => {
      await setup({
        trashCollection: TRASH_COLLECTION,
        extraCollections: [TRASHED_COLLECTION],
        route: "/collection/:slug",
        pathname: Urls.collection(TRASHED_COLLECTION),
      });

      await waitFor(() => {
        expect(getTrashItem()).toHaveAttribute("aria-selected", "true");
      });
      expect(getRegularCollectionItem()).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight the trash instead of the collection of a trashed dashboard", async () => {
      const dashboard = createMockDashboard({
        collection_id: Number(TEST_COLLECTION.id),
        archived: true,
      });
      await setup({
        trashCollection: TRASH_COLLECTION,
        openDashboard: dashboard,
        route: "/dashboard/:slug",
        pathname: `/dashboard/${dashboard.id}`,
      });

      expect(getTrashItem()).toHaveAttribute("aria-selected", "true");
      expect(getRegularCollectionItem()).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should highlight the trash instead of the collection of a trashed question", async () => {
      const card = createMockCard({
        collection_id: Number(TEST_COLLECTION.id),
        archived: true,
      });
      await setup({
        trashCollection: TRASH_COLLECTION,
        openQuestionCard: card,
        route: "/question/:slug",
        pathname: `/question/${card.id}`,
      });

      await waitFor(() => {
        expect(getTrashItem()).toHaveAttribute("aria-selected", "true");
      });
      expect(getRegularCollectionItem()).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });
  });

  describe("collection tree navigation (metabase#17339)", () => {
    const DEEP_COLLECTION = createMockCollection({
      id: 13,
      name: "Deep collection",
      location: "/11/12/",
      parent_id: 12,
      children: [],
    });
    const MIDDLE_COLLECTION = createMockCollection({
      id: 12,
      name: "Middle collection",
      location: "/11/",
      parent_id: 11,
      children: [DEEP_COLLECTION],
    });
    const TOP_COLLECTION = createMockCollection({
      id: 11,
      name: "Top collection",
      location: "/",
      children: [MIDDLE_COLLECTION],
    });

    function getTreeItem(name: string) {
      return screen.getByRole("treeitem", { name: new RegExp(name) });
    }

    function queryTreeItem(name: string) {
      return screen.queryByRole("treeitem", { name: new RegExp(name) });
    }

    function getTreeLink(name: string) {
      return within(getTreeItem(name)).getByRole("link");
    }

    function getExpandToggle(name: string) {
      return within(getTreeItem(name)).getByRole("button", { hidden: true });
    }

    it("expands with the chevron without navigating, and toggles a collection only once it is open", async () => {
      await setup({
        pathname: Urls.collection(ROOT_COLLECTION),
        route: "/collection/:slug",
        collections: [TOP_COLLECTION],
      });

      await userEvent.click(getExpandToggle(TOP_COLLECTION.name));
      expect(getTreeItem(MIDDLE_COLLECTION.name)).toBeInTheDocument();
      expect(queryTreeItem(DEEP_COLLECTION.name)).not.toBeInTheDocument();
      expect(getTreeItem("Our analytics")).toHaveAttribute(
        "aria-selected",
        "true",
      );

      await userEvent.click(getTreeLink(MIDDLE_COLLECTION.name));
      expect(getTreeItem(MIDDLE_COLLECTION.name)).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(getTreeItem(DEEP_COLLECTION.name)).toBeInTheDocument();

      await userEvent.click(getTreeLink(MIDDLE_COLLECTION.name));
      expect(queryTreeItem(DEEP_COLLECTION.name)).not.toBeInTheDocument();

      await userEvent.click(getTreeLink(TOP_COLLECTION.name));
      expect(getTreeItem(TOP_COLLECTION.name)).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(getTreeItem(MIDDLE_COLLECTION.name)).toBeInTheDocument();

      await userEvent.click(getTreeLink(TOP_COLLECTION.name));
      expect(queryTreeItem(MIDDLE_COLLECTION.name)).not.toBeInTheDocument();
      expect(queryTreeItem(DEEP_COLLECTION.name)).not.toBeInTheDocument();
    });

    it("opens a directly visited collection, shows a chevron only for collections with children, and creates new collections inside it", async () => {
      await setup({
        pathname: Urls.collection(MIDDLE_COLLECTION),
        route: "/collection/:slug",
        collections: [TOP_COLLECTION],
      });

      expect(getTreeItem(MIDDLE_COLLECTION.name)).toBeInTheDocument();
      expect(getTreeItem(DEEP_COLLECTION.name)).toBeInTheDocument();
      expect(getExpandToggle(MIDDLE_COLLECTION.name)).toBeVisible();
      // Collections without children have no chevron (metabase#14753)
      expect(getExpandToggle(DEEP_COLLECTION.name)).not.toBeVisible();
      expect(getExpandToggle("Your personal collection")).not.toBeVisible();

      await userEvent.click(
        screen.getByRole("button", { name: "Create a new collection" }),
      );
      const modal = await screen.findByRole("dialog", {
        name: "New collection",
      });
      expect(
        within(modal).getByText("Collection it's saved in"),
      ).toBeInTheDocument();
      expect(
        await within(modal).findByTestId("collection-picker-button"),
      ).toHaveTextContent(MIDDLE_COLLECTION.name);
    });
  });

  describe("Personal Collections", () => {
    it("non-admin should see not other users personal collections", async () => {
      await setup({});

      expect(
        screen.queryByText(/Other users' personal collections/i),
      ).not.toBeInTheDocument();
    });

    it("admin should see other users personal collections if there other users", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
      });
      expect(
        await screen.findByText(/Other users' personal collections/i),
      ).toBeInTheDocument();
    });

    it("should select other users' personal collections when viewing them (#79967)", async () => {
      await setup({
        pathname: Urls.otherUsersPersonalCollections(),
        route: "/collection/:slug",
        user: createMockUser({ is_superuser: true }),
      });

      const listItem = screen.getByRole("listitem", {
        name: /Other users' personal collections/i,
      });
      expect(listItem).toHaveAttribute("aria-selected", "true");
    });

    it("should not select other users' personal collections when viewing another collection (#79967)", async () => {
      await setup({
        pathname: Urls.collection(TEST_COLLECTION),
        route: "/collection/:slug",
        user: createMockUser({ is_superuser: true }),
      });

      const listItem = screen.getByRole("listitem", {
        name: /Other users' personal collections/i,
      });
      expect(listItem).toHaveAttribute("aria-selected", "false");
    });

    it("admin not should see other users personal collections if there no other users", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        activeUsersCount: 1,
      });
      expect(
        await screen.findByRole("treeitem", {
          name: /Your personal collection/i,
        }),
      ).toBeVisible();
      expect(
        screen.queryByText(/Other users' personal collections/i),
      ).not.toBeInTheDocument();
    });
  });

  describe("library", () => {
    it("should show library collections in library section instead of collections", async () => {
      await setup({
        enterprisePlugins: ["library"],
        collections: [TEST_COLLECTION, LIBRARY_COLLECTION],
      });

      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(
        within(librarySection).getByRole("treeitem", { name: "Data" }),
      ).toBeInTheDocument();
      const collectionTree = screen.getByRole("tree", {
        name: "collection-tree",
      });
      expect(
        within(collectionTree).getByText(TEST_COLLECTION.name),
      ).toBeInTheDocument();
      expect(
        within(collectionTree).queryByText(LIBRARY_COLLECTION.name),
      ).not.toBeInTheDocument();
    });

    it("should expand library section to selected collection", async () => {
      const teamCollection = createMockCollection({
        id: 23,
        name: "Team metrics",
        type: "library-metrics",
        location: "/20/22/",
        here: ["metric"],
      });
      await setup({
        enterprisePlugins: ["library"],
        collections: [
          createMockCollection({
            ...LIBRARY_COLLECTION,
            below: ["metric"],
            children: [
              createMockCollection({
                id: 22,
                name: "Metrics",
                type: "library-metrics",
                is_library_root: true,
                location: "/20/",
                below: ["metric"],
                children: [teamCollection],
              }),
            ],
          }),
        ],
        route: "/collection/:slug",
        pathname: Urls.collection(teamCollection),
      });

      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(
        await within(librarySection).findByRole("treeitem", {
          name: teamCollection.name,
        }),
      ).toHaveAttribute("aria-selected", "true");
    });

    it("should show library as regular collection without library feature", async () => {
      await setup({ collections: [TEST_COLLECTION, LIBRARY_COLLECTION] });

      const collectionTree = screen.getByRole("tree", {
        name: "collection-tree",
      });
      expect(
        within(
          within(collectionTree).getByRole("treeitem", {
            name: LIBRARY_COLLECTION.name,
          }),
        ).getByLabelText("folder icon"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("section", { name: "Library" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("remote sync", () => {
    it("should show synced collections in official collections section and keep library section while synced content is official", async () => {
      await setupRemoteSync({ isRemoteSyncEnabled: true });

      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();

      const officialSection = screen.getByRole("section", {
        name: "Official collections",
      });
      expect(
        within(officialSection).getByText("Synced reports"),
      ).toBeInTheDocument();
      expect(
        within(officialSection).queryByText("Library"),
      ).not.toBeInTheDocument();
      expect(
        within(officialSection).queryByText(TEST_COLLECTION.name),
      ).not.toBeInTheDocument();

      const collectionsSection = screen.getByRole("section", {
        name: "Collections",
      });
      expect(
        within(collectionsSection).getByText(TEST_COLLECTION.name),
      ).toBeInTheDocument();
      expect(
        within(collectionsSection).queryByText("Synced reports"),
      ).not.toBeInTheDocument();
    });

    it("should show library section for library that is not synced while remote sync is enabled", async () => {
      await setupRemoteSync({
        isRemoteSyncEnabled: true,
        libraryCollection: createMockCollection({
          ...SYNCED_LIBRARY_COLLECTION,
          is_remote_synced: false,
          children: [
            createMockCollection({
              ...METRICS_COLLECTION,
              is_remote_synced: false,
            }),
          ],
        }),
      });

      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();
      expect(
        within(
          screen.getByRole("section", { name: "Official collections" }),
        ).queryByText("Library"),
      ).not.toBeInTheDocument();
      expect(
        within(
          screen.getByRole("section", { name: "Collections" }),
        ).queryByText("Library"),
      ).not.toBeInTheDocument();
    });

    it("should show synced collections in collections section while synced content is not official", async () => {
      await setupRemoteSync({
        isRemoteSyncEnabled: true,
        isRemoteSyncMarkOfficial: false,
      });

      expect(
        screen.queryByRole("section", { name: "Official collections" }),
      ).not.toBeInTheDocument();
      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();
      const collectionsSection = screen.getByRole("section", {
        name: "Collections",
      });
      expect(
        within(collectionsSection).getByText("Synced reports"),
      ).toBeInTheDocument();
      expect(
        within(collectionsSection).getByText(TEST_COLLECTION.name),
      ).toBeInTheDocument();
    });

    it("should show synced collections in collections section and keep library section while remote sync is disabled", async () => {
      await setupRemoteSync({ isRemoteSyncEnabled: false });

      expect(
        screen.queryByRole("section", { name: "Official collections" }),
      ).not.toBeInTheDocument();
      const librarySection = screen.getByRole("section", { name: "Library" });
      expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();
      const collectionsSection = screen.getByRole("section", {
        name: "Collections",
      });
      expect(
        within(collectionsSection).getByText("Synced reports"),
      ).toBeInTheDocument();
    });
  });

  describe("error state", () => {
    it("should show error instead of navbar when root collections fail to load", async () => {
      await setup({ failingCollectionIds: ["root"] });

      expect(screen.getByText("An error occurred")).toBeInTheDocument();
      expect(screen.queryByText("Home")).not.toBeInTheDocument();
    });
  });
});
