import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import {
  createMockModelResult,
  createMockRecentModel,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

it("shows curated recents outside the first search page and excludes personal and uncurated recents", async () => {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ remote_sync: true }),
    "browse-filter-only-verified-models": true,
  });
  setupEnterpriseOnlyPlugin("remote_sync");
  const { BrowseModels } = await import("./BrowseModels");
  const searchResults = Array.from({ length: 50 }, (_, id) =>
    createMockModelResult({ id, name: `Curated model ${id}` }),
  );
  setupSearchEndpoints(searchResults, undefined, {
    curatedIds: new Set(searchResults.map(({ id }) => id)),
  });
  setupRecentViewsEndpoints([
    createMockRecentModel({
      id: 999,
      name: "Recent curated model",
      curated: true,
    }),
    createMockRecentModel({
      id: 1000,
      name: "Recent uncurated model",
      curated: false,
    }),
    createMockRecentModel({
      id: 1001,
      name: "Recent personal model",
      curated: true,
      collection_is_personal: true,
    }),
  ]);
  setupSettingsEndpoints([]);
  renderWithProviders(<BrowseModels />, {
    storeInitialState: createMockState({ settings }),
  });

  const recents = await screen.findByRole("grid", { name: "Recents" });
  expect(within(recents).getByText("Recent curated model")).toBeInTheDocument();
  expect(
    within(recents).queryByText("Recent uncurated model"),
  ).not.toBeInTheDocument();
  expect(
    within(recents).queryByText("Recent personal model"),
  ).not.toBeInTheDocument();
});
