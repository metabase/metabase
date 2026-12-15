import fetchMock from "fetch-mock";

import {
  setupEnterpriseOnlyPlugin,
  setupEnterprisePlugins,
} from "__support__/enterprise";
import {
  setupBookmarksEndpoints,
  setupBookmarksEndpointsWithError,
  setupCollectionByIdEndpoint,
  setupCollectionItemsByIdEndpoints,
  setupCollectionItemsEndpoint,
  setupDatabaseListEndpoint,
  setupListDataAppsEndpointWithError,
  setupNamespacedRootCollectionEndpoints,
  setupTokenStatusEndpoint,
  setupUnauthorizedCollectionEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState, createMockState } from "__support__/state";
import { createMockEmbeddingDataPickerState } from "__support__/state/embedding-data-picker";
import { createMockEntitiesState } from "__support__/store";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import { collectionApi } from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { reinitialize } from "metabase/plugins";
import type { EmbeddingEntityType } from "metabase/redux/store/embedding-data-picker";
import * as iframeUtils from "metabase/utils/iframe";
import type { Collection, CollectionItem } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockCollectionItemFromCollection,
  createMockDashboard,
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { useNavbarData } from "./hooks";

const SHARED_TENANT_COLLECTION = createMockCollection({
  id: 1,
  name: "Tenant Collection 1",
  namespace: "shared-tenant-collection",
});

const TOP_LEVEL_COLLECTION = createMockCollectionItem({
  id: 10,
  name: "Top level",
  model: "collection",
  location: "/",
});

const OPEN_DASHBOARD = createMockDashboard({ id: 40 });

const GRANDPARENT_COLLECTION = createMockCollection({
  id: 30,
  name: "Grandparent",
  location: "/",
});

const PARENT_COLLECTION = createMockCollection({
  id: 31,
  name: "Parent",
  location: "/30/",
});

const NESTED_COLLECTION = createMockCollection({
  id: 32,
  name: "Nested",
  location: "/30/31/",
  effective_location: "/30/31/",
  effective_ancestors: [
    createMockCollection(ROOT_COLLECTION),
    GRANDPARENT_COLLECTION,
    PARENT_COLLECTION,
  ],
});

const LIBRARY_COLLECTION = createMockCollectionItem({
  id: 20,
  name: "Library",
  model: "collection",
  type: "library",
  location: "/",
  below: ["table"],
});

const LIBRARY_DATA_COLLECTION = createMockCollectionItem({
  id: 21,
  name: "Data",
  model: "collection",
  type: "library-data",
  is_library_root: true,
  location: "/20/",
  here: ["table"],
});

type SetupOpts = {
  isSuperUser?: boolean;
  canUpload?: boolean;
  canAccessSettings?: boolean;
  isEmbeddingIframe?: boolean;
  entityTypes?: EmbeddingEntityType[];
  hasTenants?: boolean;
  sharedTenantCollections?: Collection[];
  canWriteToSharedCollectionRoot?: boolean;
  canAccessTenantSpecificCollections?: boolean;
  hasDataApps?: boolean;
  hasLibrary?: boolean;
  rootCollections?: CollectionItem[];
  libraryChildCollections?: CollectionItem[];
  canReadRootCollection?: boolean;
  hasRootCollectionError?: boolean;
  hasBookmarksError?: boolean;
  hasDataAppsError?: boolean;
  openDashboardCollection?: Collection;
};

function setup({
  isSuperUser = false,
  canUpload = false,
  canAccessSettings = false,
  isEmbeddingIframe = false,
  entityTypes,
  hasTenants = false,
  sharedTenantCollections = [],
  canWriteToSharedCollectionRoot = false,
  canAccessTenantSpecificCollections = isSuperUser,
  hasDataApps = false,
  hasLibrary = false,
  rootCollections = [],
  libraryChildCollections = [],
  canReadRootCollection = true,
  hasRootCollectionError = false,
  hasBookmarksError = false,
  hasDataAppsError = false,
  openDashboardCollection,
}: SetupOpts = {}) {
  const database = createMockDatabase({
    uploads_enabled: canUpload,
    can_upload: canUpload,
  });
  const currentUser = createMockUser({
    is_superuser: isSuperUser,
    can_write_any_collection: false,
  });

  if (canAccessSettings) {
    currentUser.permissions = {
      can_access_setting: true,
      can_access_monitoring: false,
      can_access_subscription: false,
    };
  }

  const storeInitialState = createMockState({
    currentUser,
    entities: createMockEntitiesState({
      databases: [database],
    }),
    settings: mockSettings({
      "use-tenants": hasTenants,
      "token-features": createMockTokenFeatures({
        advanced_permissions: true,
        tenants: hasTenants,
        "data-apps": hasDataApps,
        library: hasLibrary,
      }),
    }),
    ...(entityTypes && {
      embeddingDataPicker: createMockEmbeddingDataPickerState({ entityTypes }),
    }),
    ...(openDashboardCollection && {
      dashboard: createMockDashboardState({
        dashboardId: OPEN_DASHBOARD.id,
        dashboards: {
          [OPEN_DASHBOARD.id]: {
            ...OPEN_DASHBOARD,
            collection_id: openDashboardCollection.id,
            dashcards: [],
          },
        },
      }),
    }),
  });

  if (canAccessSettings) {
    // enterprise plugin is needed for advanced permissions to be returned
    setupEnterprisePlugins();
  }
  if (hasTenants) {
    setupEnterpriseOnlyPlugin("tenants");
  }
  if (hasDataApps) {
    setupEnterpriseOnlyPlugin("data-apps");
  }
  if (hasLibrary) {
    setupEnterpriseOnlyPlugin("library");
  }
  if (isEmbeddingIframe) {
    jest.spyOn(iframeUtils, "isWithinIframe").mockReturnValue(true);
  }

  setupTokenStatusEndpoint({ valid: true });
  setupDatabaseListEndpoint([database]);
  if (!canReadRootCollection) {
    setupUnauthorizedCollectionEndpoints(
      createMockCollection(ROOT_COLLECTION),
      {
        canListItems: true,
      },
    );
  }
  if (hasRootCollectionError) {
    setupCollectionByIdEndpoint({
      collections: [],
      error: "Something went wrong",
    });
  }
  setupNamespacedRootCollectionEndpoints({
    rootCollection: createMockCollection({
      ...ROOT_COLLECTION,
      can_write: canWriteToSharedCollectionRoot,
    }),
    rootCollectionItems: rootCollections,
    namespaceRootItems: {
      "shared-tenant-collection": sharedTenantCollections.map((collection) =>
        createMockCollectionItemFromCollection(collection),
      ),
    },
    forbiddenNamespaces: canAccessTenantSpecificCollections
      ? []
      : ["tenant-specific"],
  });
  if (openDashboardCollection) {
    setupCollectionByIdEndpoint({ collections: [openDashboardCollection] });
  }
  setupCollectionItemsByIdEndpoints((collectionId) =>
    collectionId === LIBRARY_COLLECTION.id ? libraryChildCollections : [],
  );
  if (hasBookmarksError) {
    setupBookmarksEndpointsWithError({ error: "Something went wrong" });
  } else {
    setupBookmarksEndpoints([]);
  }
  if (hasDataAppsError) {
    setupListDataAppsEndpointWithError();
  }

  return renderHookWithProviders(() => useNavbarData(), {
    storeInitialState,
    withRouter: true,
    initialRoute: openDashboardCollection
      ? `/dashboard/${OPEN_DASHBOARD.id}`
      : "/",
  });
}

async function setupLoaded(opts: SetupOpts) {
  const { result } = setup(opts);
  await waitFor(() => expect(result.current.isLoading).toBe(false));
  return result;
}

describe("useNavbarData", () => {
  afterEach(() => {
    jest.restoreAllMocks();
    reinitialize();
  });

  describe("canAddData", () => {
    it.each([
      { description: "an admin", opts: { isSuperUser: true } },
      { description: "a user who can upload", opts: { canUpload: true } },
      {
        description: "a user with settings access",
        opts: { canAccessSettings: true },
      },
    ])("offers Add data to $description", async ({ opts }) => {
      const result = await setupLoaded(opts);

      expect(result.current.data.canAddData).toBe(true);
    });

    it("does not offer Add data to user who can neither upload nor manage settings", async () => {
      const result = await setupLoaded({});

      expect(result.current.data.canAddData).toBe(false);
    });
  });

  describe("dataLinks", () => {
    it("offers every data link outside embedding", async () => {
      const result = await setupLoaded({ isSuperUser: true });

      expect(result.current.data.dataLinks).toEqual({
        hasDatabasesLink: true,
        hasModelsLink: true,
        hasMetricsLink: true,
        hasAddDataButton: true,
      });
    });

    it.each<{
      description: string;
      entityTypes?: EmbeddingEntityType[];
      hasDatabasesLink: boolean;
      hasModelsLink: boolean;
    }>([
      {
        description: "no entity types",
        hasDatabasesLink: true,
        hasModelsLink: true,
      },
      {
        description: "model and table entity types",
        entityTypes: ["model", "table"],
        hasDatabasesLink: true,
        hasModelsLink: true,
      },
      {
        description: "model entity type",
        entityTypes: ["model"],
        hasDatabasesLink: false,
        hasModelsLink: true,
      },
      {
        description: "table entity type",
        entityTypes: ["table"],
        hasDatabasesLink: true,
        hasModelsLink: false,
      },
    ])(
      "follows $description in full app embedding, without metrics or Add data",
      async ({ entityTypes, hasDatabasesLink, hasModelsLink }) => {
        const result = await setupLoaded({
          isSuperUser: true,
          isEmbeddingIframe: true,
          entityTypes,
        });

        expect(result.current.data.dataLinks).toEqual({
          hasDatabasesLink,
          hasModelsLink,
          hasMetricsLink: false,
          hasAddDataButton: false,
        });
      },
    );
  });

  describe("libraryCollections", () => {
    it("loads Library child collections when Library has content below", async () => {
      const result = await setupLoaded({
        hasLibrary: true,
        rootCollections: [LIBRARY_COLLECTION],
        libraryChildCollections: [LIBRARY_DATA_COLLECTION],
      });

      expect(result.current.data.libraryCollections).toEqual([
        expect.objectContaining({ id: LIBRARY_DATA_COLLECTION.id }),
      ]);
    });

    it("has no Library collections when Library has no content below", async () => {
      const result = await setupLoaded({
        hasLibrary: true,
        rootCollections: [
          createMockCollectionItem({ ...LIBRARY_COLLECTION, below: undefined }),
        ],
        libraryChildCollections: [LIBRARY_DATA_COLLECTION],
      });

      expect(result.current.data.libraryCollections).toEqual([]);
    });
  });

  describe("external collections", () => {
    it("has external collections for user who can write to shared collection root", async () => {
      const result = await setupLoaded({
        hasTenants: true,
        canWriteToSharedCollectionRoot: true,
      });

      expect(result.current.data).toMatchObject({
        hasExternalCollections: true,
        canCreateSharedCollection: true,
      });
    });

    it("has external collections for non-admin when shared collections exist", async () => {
      const result = await setupLoaded({
        hasTenants: true,
        sharedTenantCollections: [SHARED_TENANT_COLLECTION],
      });

      expect(result.current.data).toMatchObject({
        hasExternalCollections: true,
        canCreateSharedCollection: false,
        canAccessTenantSpecificCollections: false,
      });
      expect(result.current.data.sharedTenantCollections).toEqual([
        expect.objectContaining({ id: SHARED_TENANT_COLLECTION.id }),
      ]);
    });

    it("has no external collections for non-admin without shared collections", async () => {
      const result = await setupLoaded({ hasTenants: true });

      expect(result.current.data.hasExternalCollections).toBe(false);
      expect(result.current.isError).toBe(false);
    });

    it("has no external collections without tenants", async () => {
      const result = await setupLoaded({
        canWriteToSharedCollectionRoot: true,
        sharedTenantCollections: [SHARED_TENANT_COLLECTION],
      });

      expect(result.current.data).toMatchObject({
        hasExternalCollections: false,
        sharedTenantCollections: [],
      });
    });
  });

  describe("selected collection path", () => {
    it("loads child collections of selected collection's ancestors before it stops loading", async () => {
      [GRANDPARENT_COLLECTION, PARENT_COLLECTION].forEach((collection) =>
        setupCollectionItemsEndpoint({
          collection,
          collectionItems: [],
          delay: 200,
        }),
      );
      const { result, store } = setup({
        openDashboardCollection: NESTED_COLLECTION,
      });

      await waitFor(() => expect(result.current.isLoading).toBe(false));

      expect(
        [GRANDPARENT_COLLECTION, PARENT_COLLECTION].map(
          (collection) =>
            collectionApi.endpoints.listCollectionItems.select({
              id: collection.id,
              models: ["collection"],
            })(store.getState()).isSuccess,
        ),
      ).toEqual([true, true]);
      expect(
        fetchMock.callHistory.calls(
          `path:/api/collection/${NESTED_COLLECTION.id}/items`,
        ),
      ).toHaveLength(0);
      expect(
        fetchMock.callHistory.calls("path:/api/collection/root/items"),
      ).toHaveLength(1);
    });
  });

  describe("errors", () => {
    it.each([
      {
        description: "root collection",
        opts: { hasRootCollectionError: true },
      },
      { description: "bookmarks", opts: { hasBookmarksError: true } },
      {
        description: "data apps",
        opts: { hasDataApps: true, hasDataAppsError: true },
      },
    ])("reports error when loading $description fails", async ({ opts }) => {
      const result = await setupLoaded(opts);

      expect(result.current.isError).toBe(true);
    });

    it("does not report error when user cannot read root collection", async () => {
      const result = await setupLoaded({
        canReadRootCollection: false,
        rootCollections: [TOP_LEVEL_COLLECTION],
      });

      expect(result.current.isError).toBe(false);
      expect(result.current.data.rootCollection).toBeUndefined();
      expect(result.current.data.rootCollections).toEqual([
        expect.objectContaining({ id: TOP_LEVEL_COLLECTION.id }),
      ]);
    });

    it("does not report error when every request succeeds", async () => {
      const result = await setupLoaded({});

      expect(result.current.isError).toBe(false);
    });
  });
});
