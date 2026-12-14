import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupGetCollectionEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
} from "__support__/ui";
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
  isRemoteSyncMarkOfficial: boolean;
};

function setup({ isRemoteSyncMarkOfficial }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("official_collections");
  setupGetCollectionEndpoint(OFFICIAL_COLLECTION);
  renderWithProviders(
    <CollectionBadge collectionId={OFFICIAL_COLLECTION.id} />,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("CollectionBadge", () => {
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
