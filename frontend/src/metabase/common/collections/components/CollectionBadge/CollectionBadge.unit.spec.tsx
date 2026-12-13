import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
} from "__support__/ui";
import type { CollectionEssentials } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { CollectionBadge } from "./CollectionBadge";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Reports",
  authority_level: "official",
});

type SetupOpts = {
  collection?: CollectionEssentials;
  isRemoteSyncMarkOfficial: boolean;
};

function setup({
  collection = OFFICIAL_COLLECTION,
  isRemoteSyncMarkOfficial,
}: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("official_collections");
  renderWithProviders(<CollectionBadge collection={collection} />, {
    storeInitialState: createMockState({ settings }),
  });
}

describe("CollectionBadge", () => {
  it("renders supplied collection metadata and its official icon", () => {
    setup({
      collection: {
        id: 2,
        name: "Supplied Reports",
        authority_level: "official",
      },
      isRemoteSyncMarkOfficial: false,
    });

    expect(screen.getByText("Supplied Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toBeInTheDocument();
  });

  it("recognizes a personal collection from its owner", () => {
    setup({
      collection: { id: 2, name: "Personal Reports", personal_owner_id: 1 },
      isRemoteSyncMarkOfficial: false,
    });

    expect(screen.getByText("Personal Reports")).toBeInTheDocument();
    expect(getIcon("person")).toBeInTheDocument();
  });

  it("shows official icon while synced content is not official", async () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toBeInTheDocument();
    expect(queryIcon("folder")).not.toBeInTheDocument();
  });

  it("shows folder icon while synced content is official", async () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("folder")).toBeInTheDocument();
    expect(queryIcon("official_collection")).not.toBeInTheDocument();
  });
});
