import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockCollection,
  createMockSearchResult,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { InfoTextAssetLink } from "./InfoTextAssetLink";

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
    <InfoTextAssetLink
      result={createMockSearchResult({
        model: "collection",
        collection: createMockCollection({ authority_level: "official" }),
      })}
    />,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("InfoTextAssetLink", () => {
  it("labels official collection while synced content is not official", () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(screen.getByText("Official Collection")).toBeInTheDocument();
  });

  it("labels regular collection while synced content is official", () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(screen.getByText("Collection")).toBeInTheDocument();
  });
});
