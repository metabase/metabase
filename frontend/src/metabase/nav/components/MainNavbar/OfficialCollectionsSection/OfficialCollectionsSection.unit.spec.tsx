import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupCreateCollectionEndpoint,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import type { RemoteSyncType } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { OfficialCollectionsSection } from "./OfficialCollectionsSection";

const UNSYNCED_COLLECTION = createMockCollection({
  id: 5,
  name: "Unsynced",
  can_write: true,
});

const CREATED_COLLECTION = createMockCollection({
  id: 11,
  name: "Finance",
  is_remote_synced: true,
});

type SetupOpts = {
  isAdmin?: boolean;
  isExpanded?: boolean;
  remoteSyncType?: RemoteSyncType;
};

function setup({
  isAdmin = true,
  isExpanded,
  remoteSyncType = "read-write",
}: SetupOpts = {}) {
  setupUpdateSettingEndpoint();
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ ...ROOT_COLLECTION, can_write: true }),
      UNSYNCED_COLLECTION,
      CREATED_COLLECTION,
    ],
  });
  setupCreateCollectionEndpoint(CREATED_COLLECTION);
  const settings = mockSettings({
    "git-sync-enabled": true,
    "git-sync-type": remoteSyncType,
    "expand-official-collections-in-nav": isExpanded,
    "token-features": createMockTokenFeatures({ remote_sync: true }),
  });
  setupEnterpriseOnlyPlugin("remote_sync");

  renderWithProviders(
    <Route
      path="/collection/:slug"
      element={
        <OfficialCollectionsSection
          rootCollections={[
            createMockCollectionItem({
              id: 10,
              name: "Synced reports",
              model: "collection",
              is_remote_synced: true,
            }),
          ]}
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      storeInitialState: createMockState({
        settings,
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
      initialRoute: `/collection/${UNSYNCED_COLLECTION.id}`,
      withRouter: true,
      withDND: true,
    },
  );
}

function getNewCollectionButton() {
  return screen.getByRole("button", {
    name: "Create a new official collection",
  });
}

describe("OfficialCollectionsSection", () => {
  it("should be expanded by default and save collapsed state", async () => {
    setup();
    expect(
      screen.getByRole("treeitem", { name: "Synced reports" }),
    ).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: /Official collections/ }),
    );

    expect(
      screen.queryByRole("treeitem", { name: "Synced reports" }),
    ).not.toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory
          .calls("path:/api/setting/expand-official-collections-in-nav")
          .map(({ options }): unknown => JSON.parse(String(options.body))),
      ).toEqual([{ value: false }]),
    );
  });

  it("should restore collapsed state", () => {
    setup({ isExpanded: false });

    expect(
      screen.getByRole("button", { name: /Official collections/ }),
    ).toHaveAttribute("aria-expanded", "false");
    expect(
      screen.queryByRole("treeitem", { name: "Synced reports" }),
    ).not.toBeInTheDocument();
  });

  it("should create synced collection in root from unsynced collection page", async () => {
    setup();

    await userEvent.click(getNewCollectionButton());
    await userEvent.type(await screen.findByLabelText("Name"), "Finance");
    await userEvent.click(screen.getByRole("button", { name: "Create" }));

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(
      fetchMock.callHistory
        .calls("path:/api/collection", { method: "POST" })
        .map(({ options }): unknown => JSON.parse(String(options.body))),
    ).toEqual([
      expect.objectContaining({
        name: "Finance",
        parent_id: null,
        is_remote_synced: true,
      }),
    ]);
  });

  it.each<{ scenario: string; opts: SetupOpts }>([
    { scenario: "non-admin", opts: { isAdmin: false } },
    {
      scenario: "read-only instance",
      opts: { remoteSyncType: "read-only" },
    },
  ])("should not show new collection button for $scenario", ({ opts }) => {
    setup(opts);

    expect(
      screen.getByRole("treeitem", { name: "Synced reports" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", {
        name: "Create a new official collection",
      }),
    ).not.toBeInTheDocument();
  });
});
