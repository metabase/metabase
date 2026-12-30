import {
  setupEnterpriseOnlyPlugin,
  setupEnterprisePlugins,
} from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import {
  createMockAdminState,
  createMockPermissionsState,
  createMockState,
  seedApiQueryCache,
} from "__support__/state";
import type { State } from "metabase/redux/store";
import type { CollectionPermissions } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  getCurrentTenantCollectionId,
  getIsTenantDirty,
  getTenantCollectionsSidebar,
  tenantCollectionsQuery,
} from "./selectors";

// Note: The more complex selectors
// (getTenantCollectionsPermissionEditor, getTenantCollectionEntity)
// depend on entity framework state which requires full store setup.
// These are better tested via integration tests.

const ADMIN_GROUP_ID = 2;
const ALL_USERS_GROUP_ID = 1;

const createMockStateWithPermissions = ({
  tenantCollectionPermissions = {},
  originalTenantCollectionPermissions = {},
}: {
  tenantCollectionPermissions?: CollectionPermissions;
  originalTenantCollectionPermissions?: CollectionPermissions;
} = {}): State => {
  const state = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ tenants: true }),
    }),
    admin: createMockAdminState({
      permissions: createMockPermissionsState({
        tenantCollectionPermissions,
        originalTenantCollectionPermissions,
      }),
    }),
  });

  return state;
};

const OFFICIAL_TENANT_COLLECTION = createMockCollection({
  id: 100,
  name: "Shared reports",
  namespace: "shared-tenant-collection",
  authority_level: "official",
});

type SetupSidebarItemOpts = {
  isRemoteSyncMarkOfficial: boolean;
};

const setupSidebarItem = ({
  isRemoteSyncMarkOfficial,
}: SetupSidebarItemOpts) => {
  const state = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        tenants: true,
        official_collections: true,
      }),
      "git-sync-enabled": true,
      "git-sync-mark-official": isRemoteSyncMarkOfficial,
    }),
  });
  setupEnterpriseOnlyPlugin("official_collections");
  const sidebar = getTenantCollectionsSidebar(
    {
      ...state,
      "metabase-api": seedApiQueryCache(state["metabase-api"], [
        {
          endpointName: "listCollectionsTree",
          arg: tenantCollectionsQuery,
          value: [OFFICIAL_TENANT_COLLECTION],
        },
      ]),
    },
    { params: {} },
  );
  return sidebar.entityGroups
    .flat()
    .find((item) => item.id === OFFICIAL_TENANT_COLLECTION.id);
};

describe("TenantCollectionPermissionsPage selectors", () => {
  beforeEach(() => {
    setupEnterprisePlugins();
  });

  describe("tenantCollectionsQuery", () => {
    it("should have correct query parameters", () => {
      expect(tenantCollectionsQuery).toEqual({
        "exclude-other-user-collections": true,
        "exclude-archived": true,
        namespace: "shared-tenant-collection",
      });
    });
  });

  describe("getIsTenantDirty", () => {
    it("should return false when permissions are unchanged", () => {
      const permissions: CollectionPermissions = {
        [ADMIN_GROUP_ID]: { root: "write", 100: "write" },
        [ALL_USERS_GROUP_ID]: { root: "none", 100: "none" },
      };

      const state = createMockStateWithPermissions({
        tenantCollectionPermissions: permissions,
        originalTenantCollectionPermissions: permissions,
      });

      expect(getIsTenantDirty(state)).toBe(false);
    });

    it("should return true when permissions are changed", () => {
      const state = createMockStateWithPermissions({
        tenantCollectionPermissions: {
          [ADMIN_GROUP_ID]: { root: "write", 100: "write" },
          [ALL_USERS_GROUP_ID]: { root: "read", 100: "read" },
        },
        originalTenantCollectionPermissions: {
          [ADMIN_GROUP_ID]: { root: "write", 100: "write" },
          [ALL_USERS_GROUP_ID]: { root: "none", 100: "none" },
        },
      });

      expect(getIsTenantDirty(state)).toBe(true);
    });

    it("should return false when both are empty objects", () => {
      const state = createMockStateWithPermissions({
        tenantCollectionPermissions: {},
        originalTenantCollectionPermissions: {},
      });

      expect(getIsTenantDirty(state)).toBe(false);
    });

    it("should detect deeply nested permission changes", () => {
      const state = createMockStateWithPermissions({
        tenantCollectionPermissions: {
          [ADMIN_GROUP_ID]: { root: "write", 100: "write", 101: "read" },
        },
        originalTenantCollectionPermissions: {
          [ADMIN_GROUP_ID]: { root: "write", 100: "write", 101: "none" },
        },
      });

      expect(getIsTenantDirty(state)).toBe(true);
    });
  });

  describe("getCurrentTenantCollectionId", () => {
    it("should return undefined when collectionId is null", () => {
      const state = createMockStateWithPermissions();
      // Unjustified type cast. FIXME
      const props = { params: { collectionId: null as any } };

      expect(getCurrentTenantCollectionId(state, props)).toBeUndefined();
    });

    it("should return undefined when collectionId is undefined", () => {
      const state = createMockStateWithPermissions();
      // Unjustified type cast. FIXME
      const props = { params: { collectionId: undefined as any } };

      expect(getCurrentTenantCollectionId(state, props)).toBeUndefined();
    });

    it("should return root for root collection", () => {
      const state = createMockStateWithPermissions();
      const props = { params: { collectionId: "root" } };

      expect(getCurrentTenantCollectionId(state, props)).toBe("root");
    });

    it("should return parsed integer for string numeric collection id", () => {
      const state = createMockStateWithPermissions();
      const props = { params: { collectionId: "100" } };

      expect(getCurrentTenantCollectionId(state, props)).toBe(100);
    });

    it("should handle numeric collection id", () => {
      const state = createMockStateWithPermissions();
      // Unjustified type cast. FIXME
      const props = { params: { collectionId: 100 as any } };

      expect(getCurrentTenantCollectionId(state, props)).toBe(100);
    });

    it("should handle large collection ids", () => {
      const state = createMockStateWithPermissions();
      const props = { params: { collectionId: "999999" } };

      expect(getCurrentTenantCollectionId(state, props)).toBe(999999);
    });
  });

  describe("getTenantCollectionsSidebar", () => {
    it("shows official icon while synced content is not official", () => {
      expect(
        setupSidebarItem({ isRemoteSyncMarkOfficial: false }),
      ).toMatchObject({ icon: { name: "official_collection" } });
    });

    it("shows folder icon while synced content is official", () => {
      expect(
        setupSidebarItem({ isRemoteSyncMarkOfficial: true }),
      ).toMatchObject({ icon: { name: "folder" } });
    });
  });
});
