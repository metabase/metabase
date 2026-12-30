import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupCollectionItemsEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
} from "__support__/ui";
import {
  createMockCollectionItem,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { SavedEntityList } from "./SavedEntityList";

const COLLECTION_ID = 1;

type SetupOpts = {
  isRemoteSyncMarkOfficial: boolean;
};

function setup({ isRemoteSyncMarkOfficial }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ content_verification: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("content_verification");
  setupCollectionItemsEndpoint({
    collection: { id: COLLECTION_ID },
    collectionItems: [
      createMockCollectionItem({
        name: "Orders",
        moderated_status: "verified",
      }),
    ],
  });
  renderWithProviders(
    <SavedEntityList
      type="question"
      collectionId={COLLECTION_ID}
      onSelect={jest.fn<void, []>()}
    />,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("SavedEntityList", () => {
  it("shows verified icon while synced content is not official", async () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(await screen.findByText("Orders")).toBeInTheDocument();
    expect(getIcon("verified")).toBeInTheDocument();
  });

  it("hides verified icon while synced content is official", async () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(await screen.findByText("Orders")).toBeInTheDocument();
    expect(queryIcon("verified")).not.toBeInTheDocument();
  });
});
