import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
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

import { CollectionCaption } from "./CollectionCaption";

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
  renderWithProviders(
    <CollectionCaption
      collection={createMockCollection({
        name: "Reports",
        authority_level: "official",
        archived: true,
      })}
      onUpdateCollection={jest.fn<void, []>()}
    />,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("CollectionCaption", () => {
  it("shows official icon of trashed official collection while synced content is not official", () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(screen.getByText("Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toBeInTheDocument();
    expect(queryIcon("folder")).not.toBeInTheDocument();
  });

  it("shows folder icon of trashed official collection while synced content is official", () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(screen.getByText("Reports")).toBeInTheDocument();
    expect(getIcon("folder")).toBeInTheDocument();
    expect(queryIcon("official_collection")).not.toBeInTheDocument();
  });
});
