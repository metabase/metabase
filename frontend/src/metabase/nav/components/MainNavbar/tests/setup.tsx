import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardsEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpointWithError,
  setupCollectionTreeItemsEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupLibraryEndpoints,
  setupSearchEndpoints,
  setupSettingEndpoint,
  setupStatefulBookmarksEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockDashboardState,
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { dayjs } from "metabase/dayjs";
import type { DashboardState } from "metabase/redux/store";
import { Route } from "metabase/router";
import * as iframeUtils from "metabase/utils/iframe";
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
  createMockCollection,
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { MainNavbar } from "../MainNavbar";

export type SetupOpts = {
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
  libraryCollection?: Collection;
  isRemoteSyncEnabled?: boolean;
};

export const PERSONAL_COLLECTION_BASE = createMockCollection({
  id: 1,
  name: "John Doe Personal Collection",
  originalName: "John's Personal Collection",
});

export const NESTED_COLLECTION = createMockCollection({
  id: 3,
  name: "Nested collection",
  location: "/2/",
  parent_id: 2,
});

export const TEST_COLLECTION = createMockCollection({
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

export async function setup({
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
  libraryCollection,
  isRemoteSyncEnabled = false,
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

  if (libraryCollection) {
    setupLibraryEndpoints({
      hasLibrary: true,
      library: {
        id: Number(libraryCollection.id),
        name: libraryCollection.name,
        here: libraryCollection.here,
        below: libraryCollection.below,
        is_remote_synced: libraryCollection.is_remote_synced,
      },
    });
  }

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
      "remote-sync-enabled": isRemoteSyncEnabled,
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

export async function setupCollectionPage({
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
