import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
} from "__support__/ui";
import type { CollectionEssentials, Settings } from "metabase-types/api";
import {
  createMockCollection,
  createMockSettings,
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
  settings?: Settings;
};

function setup({
  collection = OFFICIAL_COLLECTION,
  settings = createMockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": false,
  }),
}: SetupOpts = {}) {
  const settingsState = mockSettings(settings);
  setupEnterpriseOnlyPlugin("official_collections");
  renderWithProviders(<CollectionBadge collection={collection} />, {
    storeInitialState: createMockState({ settings: settingsState }),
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
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: true,
        }),
        "git-sync-enabled": true,
        "git-sync-mark-official": false,
      }),
    });

    expect(screen.getByText("Supplied Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toBeInTheDocument();
  });

  it("recognizes a personal collection from its owner", () => {
    setup({
      collection: { id: 2, name: "Personal Reports", personal_owner_id: 1 },
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: true,
        }),
        "git-sync-enabled": true,
        "git-sync-mark-official": false,
      }),
    });

    expect(screen.getByText("Personal Reports")).toBeInTheDocument();
    expect(getIcon("person")).toBeInTheDocument();
  });

  it("shows official icon while synced content is not official", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: true,
        }),
        "git-sync-enabled": true,
        "git-sync-mark-official": false,
      }),
    });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("official_collection")).toBeInTheDocument();
    expect(queryIcon("folder")).not.toBeInTheDocument();
  });

  it("shows folder icon while synced content is official", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: true,
        }),
        "git-sync-enabled": true,
        "git-sync-mark-official": true,
      }),
    });
    expect(await screen.findByText("Reports")).toBeInTheDocument();
    expect(getIcon("folder")).toBeInTheDocument();
    expect(queryIcon("official_collection")).not.toBeInTheDocument();
  });
});
