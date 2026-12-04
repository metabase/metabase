import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders, renderWithProviders } from "__support__/ui";
import { createMockModelResult } from "metabase/browse/models/test-utils";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  filterOutItemsFromInstanceAnalytics,
  getCollectionType,
  isRegularCollection,
  useGetIcon,
} from "./utils";

describe("Collections plugin utils", () => {
  const COLLECTION = {
    NO_AUTHORITY_LEVEL: createMockCollection({
      id: "root",
      name: "Our analytics",
    }),
    REGULAR: createMockCollection({ authority_level: null }),
    OFFICIAL: createMockCollection({ authority_level: "official" }),
  };

  describe("isRegularCollection", () => {
    it("returns 'true' if collection is missing an authority level", () => {
      const collection = COLLECTION.NO_AUTHORITY_LEVEL;
      expect(
        isRegularCollection(collection, { isRemoteSyncEnabled: false }),
      ).toBe(true);
    });

    it("returns 'true' for regular collections", () => {
      const collection = COLLECTION.REGULAR;
      expect(
        isRegularCollection(collection, { isRemoteSyncEnabled: false }),
      ).toBe(true);
    });

    it("returns 'false' for official collections", () => {
      const collection = COLLECTION.OFFICIAL;
      expect(
        isRegularCollection(collection, { isRemoteSyncEnabled: false }),
      ).toBe(false);
    });

    it("returns 'true' for official collections when remote sync is enabled", () => {
      const collection = COLLECTION.OFFICIAL;
      expect(
        isRegularCollection(collection, { isRemoteSyncEnabled: true }),
      ).toBe(true);
    });
  });

  describe("getCollectionType", () => {
    it("regular collection", () => {
      const collection = createMockCollection();
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: false }).icon,
      ).toBe("folder");
    });

    it("official collection", () => {
      const collection = createMockCollection({ authority_level: "official" });
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: false }).icon,
      ).toBe("official_collection");
    });

    it("official collection when remote sync is enabled", () => {
      const collection = createMockCollection({ authority_level: "official" });
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: true }).icon,
      ).toBe("folder");
    });

    it("instance analytics collection when remote sync is enabled", () => {
      const collection = createMockCollection({ type: "instance-analytics" });
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: true }).icon,
      ).toBe("audit");
    });

    it("instance analytics collection", () => {
      const collection = createMockCollection({ type: "instance-analytics" });
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: false }).icon,
      ).toBe("audit");
    });

    it("root collection", () => {
      const collection = createMockCollection();
      expect(
        getCollectionType(collection, { isRemoteSyncEnabled: false }).type,
      ).toBe(null);
      expect(getCollectionType({}, { isRemoteSyncEnabled: false }).type).toBe(
        null,
      );
    });
  });

  describe("useGetIcon", () => {
    const createGetIcon = ({ isRemoteSyncEnabled = false } = {}) => {
      const { result } = renderHookWithProviders(() => useGetIcon(), {
        storeInitialState: createMockState({
          settings: mockSettings({
            "remote-sync-enabled": isRemoteSyncEnabled,
          }),
        }),
      });
      return result.current;
    };

    it("should return the default icon for a regular collection", () => {
      const getIcon = createGetIcon();
      expect(getIcon({ model: "collection" })).toEqual({ name: "folder" });
    });

    it("should return the default icon for a regular dashboard", () => {
      const getIcon = createGetIcon();
      expect(getIcon({ model: "dashboard" })).toEqual({
        name: "dashboard",
      });
    });

    it("should return the default icon for a regular question", () => {
      const getIcon = createGetIcon();
      expect(getIcon({ model: "card" })).toEqual({ name: "table2" });
    });

    describe("enterprise icons", () => {
      it("should return the correct icon for an instance analytics collection", () => {
        const getIcon = createGetIcon();
        expect(
          getIcon({ model: "collection", type: "instance-analytics" }),
        ).toEqual({ name: "audit" });
      });

      it("should return the correct icon for an official collection", () => {
        const getIcon = createGetIcon();
        expect(
          getIcon({ model: "collection", authority_level: "official" }),
        ).toEqual({
          name: "official_collection",
          color: "core-yellow-saturated",
          tooltip: "Official collection",
        });
      });

      it("should return the correct icon for a remote synced collection", () => {
        const getIcon = createGetIcon();
        expect(
          getIcon({ model: "collection", is_remote_synced: true }),
        ).toEqual({ name: "synced_collection" });
      });

      it("should return the correct icon for a remote synced entity", () => {
        const getIcon = createGetIcon();
        expect(getIcon({ model: "dashboard", is_remote_synced: true })).toEqual(
          { name: "dashboard" },
        );
      });

      it("official collection in search", () => {
        const collection = {
          id: 101,
          collection_authority_level: "official",
          model: "collection" as const,
        };
        const getIcon = createGetIcon();
        expect(getIcon(collection).name).toBe("official_collection");
      });

      it("should return the correct icon for an official model", () => {
        const getIcon = createGetIcon();
        expect(
          getIcon({ model: "dataset", moderated_status: "verified" }),
        ).toEqual({ name: "model_with_badge" });
      });

      it("should return the regular icon for an official collection when remote sync is enabled", () => {
        const getIcon = createGetIcon({ isRemoteSyncEnabled: true });
        expect(
          getIcon({ model: "collection", authority_level: "official" }),
        ).toEqual({ name: "folder" });
      });

      it("should return the regular icon for a verified model when remote sync is enabled", () => {
        const getIcon = createGetIcon({ isRemoteSyncEnabled: true });
        expect(
          getIcon({ model: "dataset", moderated_status: "verified" }),
        ).toEqual({ name: "model" });
      });
    });
  });

  describe("filterOutItemsFromInstanceAnalytics", () => {
    const state = createMockState({
      settings: mockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
        }),
      }),
    });

    beforeEach(() => {
      setupEnterprisePlugins();
    });

    it("should filter out items directly in an instance analytics collection", () => {
      renderWithProviders(<></>, {
        storeInitialState: state,
      });
      // Ids must be distinct because we cache based on id
      const items = [
        createMockModelResult({
          id: 0,
          name: "filter this out",
          collection: createMockCollection({
            id: 1,
            type: "instance-analytics",
          }),
        }),
        createMockModelResult({
          id: 2,
          name: "filter this out",
          collection: createMockCollection({
            id: 3,
            effective_ancestors: [
              createMockCollection({
                id: 4,
                type: "instance-analytics",
              }),
            ],
          }),
        }),
        createMockModelResult({
          id: 5,
          name: "filter this out",
          collection: createMockCollection({
            id: 6,
            effective_ancestors: [
              createMockCollection({ id: 7 }),
              createMockCollection({ id: 8, type: "instance-analytics" }),
            ],
          }),
        }),
        createMockModelResult({
          id: 9,
          name: "keep this",
          collection: createMockCollection({ id: 10 }),
        }),
      ];

      const result = filterOutItemsFromInstanceAnalytics(items);
      expect(result).toHaveLength(1);
      expect(result[0].name).toBe("keep this");
    });

    it("should handle empty input array", () => {
      renderWithProviders(<></>, {
        storeInitialState: state,
      });
      const result = filterOutItemsFromInstanceAnalytics([]);
      expect(result).toEqual([]);
    });
  });
});
