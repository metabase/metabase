import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import {
  createMockCollection,
  createMockSearchResult,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  filterOutItemsFromInstanceAnalytics,
  getCollectionTypeConfig,
  isRegularCollection,
} from "./utils";

const TOKEN_FEATURES = createMockTokenFeatures({
  official_collections: true,
  audit_app: true,
  remote_sync: true,
  content_verification: true,
});

describe("Collections > utils (enterprise)", () => {
  beforeEach(() => {
    mockSettings({ "token-features": TOKEN_FEATURES });
    setupEnterprisePlugins();
  });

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
        isRegularCollection(collection, { isSyncedContentOfficial: false }),
      ).toBe(true);
    });

    it("returns 'true' for regular collections", () => {
      const collection = COLLECTION.REGULAR;
      expect(
        isRegularCollection(collection, { isSyncedContentOfficial: false }),
      ).toBe(true);
    });

    it("returns 'false' for official collections", () => {
      const collection = COLLECTION.OFFICIAL;
      expect(
        isRegularCollection(collection, { isSyncedContentOfficial: false }),
      ).toBe(false);
    });

    it("returns 'true' for official collections when synced content is official", () => {
      const collection = COLLECTION.OFFICIAL;
      expect(
        isRegularCollection(collection, { isSyncedContentOfficial: true }),
      ).toBe(true);
    });
  });

  describe("getCollectionTypeConfig", () => {
    it("regular collection", () => {
      const collection = createMockCollection();
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: false })
          .icon,
      ).toBe("folder");
    });

    it("official collection", () => {
      const collection = createMockCollection({ authority_level: "official" });
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: false })
          .icon,
      ).toBe("official_collection");
    });

    it("official collection when synced content is official", () => {
      const collection = createMockCollection({ authority_level: "official" });
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: true })
          .icon,
      ).toBe("folder");
    });

    it("instance analytics collection when synced content is official", () => {
      const collection = createMockCollection({ type: "instance-analytics" });
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: true })
          .icon,
      ).toBe("audit");
    });

    it("instance analytics collection", () => {
      const collection = createMockCollection({ type: "instance-analytics" });
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: false })
          .icon,
      ).toBe("audit");
    });

    it("root collection", () => {
      const collection = createMockCollection();
      expect(
        getCollectionTypeConfig(collection, { isSyncedContentOfficial: false })
          .type,
      ).toBe(null);
      expect(
        getCollectionTypeConfig({}, { isSyncedContentOfficial: false }).type,
      ).toBe(null);
    });
  });

  describe("filterOutItemsFromInstanceAnalytics", () => {
    it("should filter out items directly in an instance analytics collection", () => {
      const items = [
        createMockSearchResult({
          id: 0,
          name: "filter this out",
          collection: createMockCollection({
            id: 1,
            type: "instance-analytics",
          }),
        }),
        createMockSearchResult({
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
        createMockSearchResult({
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
        createMockSearchResult({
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
      const result = filterOutItemsFromInstanceAnalytics([]);
      expect(result).toEqual([]);
    });
  });
});
