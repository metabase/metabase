import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupCollectionsEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { Collection } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { OfficialCollectionsWarning } from "./OfficialCollectionsWarning";

const TITLE =
  "Official collections and verification are hidden with git integration";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Sales",
  authority_level: "official",
});
const REGULAR_COLLECTION = createMockCollection({
  id: 2,
  name: "Marketing",
  authority_level: null,
});

type SetupOpts = {
  collections: Collection[];
};

function setup({ collections }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
  });
  setupEnterpriseOnlyPlugin("official_collections");
  setupCollectionsEndpoints({ collections });
  renderWithProviders(<OfficialCollectionsWarning />, {
    storeInitialState: createMockState({ settings }),
  });
}

describe("OfficialCollectionsWarning (enterprise)", () => {
  it("shows warning when official collections exist", async () => {
    setup({ collections: [REGULAR_COLLECTION, OFFICIAL_COLLECTION] });

    expect(await screen.findByText(TITLE)).toBeInTheDocument();
  });

  it("hides warning without official collections", async () => {
    setup({ collections: [REGULAR_COLLECTION] });

    await waitFor(() =>
      expect(fetchMock.callHistory.called("collection-list")).toBe(true),
    );
    await fetchMock.callHistory.flush(true);
    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
  });
});
