import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders } from "__support__/ui";
import type { ObjectWithModel } from "metabase/common/utils/icon";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { useGetIcon } from "./use-icon";

const TOKEN_FEATURES = createMockTokenFeatures({
  official_collections: true,
  audit_app: true,
  remote_sync: true,
  content_verification: true,
});

describe("useGetIcon (enterprise)", () => {
  beforeEach(() => {
    mockSettings({ "token-features": TOKEN_FEATURES });
    setupEnterprisePlugins();
  });

  const createGetIcon = ({ isRemoteSyncEnabled = false } = {}) => {
    const { result } = renderHookWithProviders(() => useGetIcon(), {
      storeInitialState: createMockState({
        settings: mockSettings({
          "token-features": TOKEN_FEATURES,
          "git-sync-enabled": isRemoteSyncEnabled,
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
      const getIcon = createGetIcon({ isRemoteSyncEnabled: true });
      expect(getIcon({ model: "collection", is_remote_synced: true })).toEqual({
        name: "synced_collection",
      });
    });

    it("should return regular icon for remote synced collection when remote sync is disabled", () => {
      const getIcon = createGetIcon({ isRemoteSyncEnabled: false });
      expect(getIcon({ model: "collection", is_remote_synced: true })).toEqual({
        name: "folder",
      });
    });

    it("should return the correct icon for a remote synced entity", () => {
      const getIcon = createGetIcon();
      expect(getIcon({ model: "dashboard", is_remote_synced: true })).toEqual({
        name: "dashboard",
      });
    });

    it("official collection in search", () => {
      const collection: ObjectWithModel = {
        id: 101,
        collection_authority_level: "official",
        model: "collection",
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

    it("should return the official icon for an official collection when remote sync is enabled", () => {
      const getIcon = createGetIcon({ isRemoteSyncEnabled: true });
      expect(
        getIcon({ model: "collection", authority_level: "official" }),
      ).toEqual({
        name: "official_collection",
        color: "core-yellow-saturated",
        tooltip: "Official collection",
      });
    });

    it("should return the verified icon for a verified model when remote sync is enabled", () => {
      const getIcon = createGetIcon({ isRemoteSyncEnabled: true });
      expect(
        getIcon({ model: "dataset", moderated_status: "verified" }),
      ).toEqual({ name: "model_with_badge" });
    });
  });
});
