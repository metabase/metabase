import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { CollectionAuthorityLevelDisplay } from "./CollectionAuthorityLevelDisplay";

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
    <CollectionAuthorityLevelDisplay
      collection={createMockCollection({ authority_level: "official" })}
    />,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("CollectionAuthorityLevelDisplay", () => {
  it("shows official collection while synced content is not official", () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(screen.getByText("Official collection")).toBeInTheDocument();
  });

  it("hides official collection while synced content is official", () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(screen.queryByText("Official collection")).not.toBeInTheDocument();
  });
});
