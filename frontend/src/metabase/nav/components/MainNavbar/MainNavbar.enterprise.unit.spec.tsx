import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupBookmarksEndpoints,
  setupCollectionItemsByIdEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupSettingEndpoint,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import type { CollectionId, User } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { MainNavbar } from "./MainNavbar";

const SYNCED_COLLECTION = createMockCollectionItem({
  id: 10,
  name: "Synced collection",
  model: "collection",
  is_remote_synced: true,
  here: [],
});

const REGULAR_USER = createMockUser({ id: 1 });

const TENANT_USER = createMockUser({
  id: 2,
  tenant_id: 1,
  tenant_collection_id: 77,
});

type SetupOpts = {
  currentUser: User;
};

function setup({ currentUser }: SetupOpts) {
  const settings = mockSettings({
    "remote-sync-enabled": true,
    "token-features": createMockTokenFeatures({ remote_sync: true }),
  });
  setupEnterpriseOnlyPlugin("remote_sync");
  setupCollectionsEndpoints({
    collections: [],
    rootCollection: createMockCollection(ROOT_COLLECTION),
  });
  setupDatabasesEndpoints([createMockDatabase()]);
  setupUpdateSettingEndpoint();
  setupSettingEndpoint({ settingKey: "version-info", settingValue: {} });
  setupBookmarksEndpoints([]);
  setupCollectionItemsByIdEndpoints((id: CollectionId) =>
    id === "root" ? [SYNCED_COLLECTION] : [],
  );

  renderWithProviders(<Route path="/" element={<MainNavbar />} />, {
    storeInitialState: createMockState({ currentUser, settings }),
    withRouter: true,
    withDND: true,
    initialRoute: "/",
  });
}

describe("MainNavbar (enterprise)", () => {
  describe("official collections tab", () => {
    it("should list synced collections in official collections tab", async () => {
      setup({ currentUser: REGULAR_USER });

      expect(
        await screen.findByRole("tab", { name: "Official collections" }),
      ).toBeInTheDocument();
      const tree = await screen.findByRole("tree", { name: "collection-tree" });
      await fetchMock.callHistory.flush(true);
      expect(
        within(tree).queryByText(SYNCED_COLLECTION.name),
      ).not.toBeInTheDocument();
    });

    it("should list synced collections in collections tab for tenant users", async () => {
      setup({ currentUser: TENANT_USER });

      const tree = await screen.findByRole("tree", { name: "collection-tree" });
      expect(
        await within(tree).findByText(SYNCED_COLLECTION.name),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: "Official collections" }),
      ).not.toBeInTheDocument();
    });
  });
});
