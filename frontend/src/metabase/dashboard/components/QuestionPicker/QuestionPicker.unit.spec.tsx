import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionItemsEndpoint,
  setupListCollectionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { QuestionPicker } from "./QuestionPicker";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Reports",
  location: "/",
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
  setupListCollectionsEndpoint([
    createMockCollection(ROOT_COLLECTION),
    OFFICIAL_COLLECTION,
  ]);
  setupCollectionItemsEndpoint({
    collection: { id: ROOT_COLLECTION.id },
    collectionItems: [],
  });
  renderWithProviders(
    <MockDashboardContext>
      <QuestionPicker onSelect={jest.fn<void, []>()} />
    </MockDashboardContext>,
    { storeInitialState: createMockState({ settings }) },
  );
}

describe("QuestionPicker", () => {
  it("shows official collection while synced content is not official", async () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toHaveStyle({
      color: "var(--mantine-color-core-yellow-saturated-text)",
    });
    expect(queryIcon("folder")).not.toBeInTheDocument();
  });

  it("shows regular collection while synced content is official", async () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("folder")).toHaveStyle({
      color: "var(--mantine-color-text-secondary-text)",
    });
    expect(queryIcon("official_collection")).not.toBeInTheDocument();
  });
});
