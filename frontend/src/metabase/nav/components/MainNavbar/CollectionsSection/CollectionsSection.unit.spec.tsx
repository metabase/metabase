import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { Collection } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItemFromCollection,
  createMockRemoteSyncWorktree,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { CollectionsSection } from "./CollectionsSection";

const REGULAR_COLLECTION = createMockCollection({
  id: 1,
  name: "Reports",
  location: "/",
});

const SYNCED_COLLECTION = createMockCollection({
  id: 2,
  name: "Synced reports",
  location: "/",
  is_remote_synced: true,
});

type SetupOpts = {
  isRemoteSyncMarkOfficial?: boolean;
  isDefaultWorktree?: boolean;
  collections?: Collection[];
};

function setup({
  isRemoteSyncMarkOfficial = true,
  isDefaultWorktree = true,
  collections = [REGULAR_COLLECTION, SYNCED_COLLECTION],
}: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ remote_sync: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("remote_sync");
  renderWithProviders(
    <Route
      path="/"
      element={
        <CollectionsSection
          rootCollection={undefined}
          rootCollections={collections.map((collection) =>
            createMockCollectionItemFromCollection(collection),
          )}
          sharedTenantCollections={[]}
          hasExternalCollections={false}
          navbarSelection={{}}
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      withRouter: true,
      withDND: true,
      storeInitialState: createMockState({
        settings,
        currentUser: createMockUser({
          is_superuser: true,
          can_write_any_collection: true,
          worktree: createMockRemoteSyncWorktree({
            is_default: isDefaultWorktree,
          }),
        }),
      }),
    },
  );
}

describe("CollectionsSection", () => {
  it("shows synced collections while synced content is not official", () => {
    setup({ isRemoteSyncMarkOfficial: false });
    expect(screen.getByText(REGULAR_COLLECTION.name)).toBeInTheDocument();
    expect(screen.getByText(SYNCED_COLLECTION.name)).toBeInTheDocument();
  });

  it("hides synced collections while synced content is official", () => {
    setup({ isRemoteSyncMarkOfficial: true });
    expect(screen.getByText(REGULAR_COLLECTION.name)).toBeInTheDocument();
    expect(screen.queryByText(SYNCED_COLLECTION.name)).not.toBeInTheDocument();
  });

  it.each<{ scenario: string; opts: SetupOpts }>([
    { scenario: "in default worktree", opts: { isDefaultWorktree: true } },
    {
      scenario: "in other worktree without official collections",
      opts: { isDefaultWorktree: false, collections: [REGULAR_COLLECTION] },
    },
    {
      scenario: "in other worktree while synced content is not official",
      opts: { isDefaultWorktree: false, isRemoteSyncMarkOfficial: false },
    },
  ])("shows new collection button $scenario", ({ opts }) => {
    setup(opts);
    expect(
      screen.getByRole("button", { name: "Create a new collection" }),
    ).toBeInTheDocument();
  });

  it("hides new collection button in other worktree with official collections", () => {
    setup({ isDefaultWorktree: false });
    expect(screen.getByText(REGULAR_COLLECTION.name)).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Create a new collection" }),
    ).not.toBeInTheDocument();
  });
});
