import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState, seedApiQueryCache } from "__support__/state";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  collectionsQuery,
  getCollectionsSidebar,
} from "./collection-permissions";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Reports",
  authority_level: "official",
});

type SetupOpts = {
  isRemoteSyncMarkOfficial: boolean;
};

function setup({ isRemoteSyncMarkOfficial }: SetupOpts) {
  const state = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ official_collections: true }),
      "git-sync-enabled": true,
      "git-sync-mark-official": isRemoteSyncMarkOfficial,
    }),
  });
  setupEnterpriseOnlyPlugin("official_collections");
  const sidebar = getCollectionsSidebar(
    {
      ...state,
      "metabase-api": seedApiQueryCache(state["metabase-api"], [
        {
          endpointName: "listCollectionsTree",
          arg: collectionsQuery,
          value: [OFFICIAL_COLLECTION],
        },
      ]),
    },
    { params: {} },
  );
  return sidebar.entityGroups
    .flat()
    .find((item) => item.id === OFFICIAL_COLLECTION.id);
}

describe("getCollectionsSidebar", () => {
  it("shows official icon while synced content is not official", () => {
    expect(setup({ isRemoteSyncMarkOfficial: false })).toMatchObject({
      icon: { name: "official_collection" },
    });
  });

  it("shows folder icon while synced content is official", () => {
    expect(setup({ isRemoteSyncMarkOfficial: true })).toMatchObject({
      icon: { name: "folder" },
    });
  });
});
