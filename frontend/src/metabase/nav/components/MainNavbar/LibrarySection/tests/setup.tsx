import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionTreeItemsEndpoints,
  setupCollectionsEndpoints,
  setupLibraryEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import type { State } from "metabase/redux/store";
import { Route } from "metabase/router";
import type { Collection } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { LibrarySection } from "../LibrarySection";

export const createChildCollection = (
  overrides: Partial<Collection> = {},
): Collection =>
  createMockCollection({
    id: 10,
    name: "Metrics",
    type: "library-metrics",
    is_library_root: true,
    location: "/1/",
    here: ["card"],
    below: ["card"],
    ...overrides,
  });
export const createLibraryCollection = (
  overrides: Partial<Collection> = {},
): Collection =>
  createMockCollection({
    id: 1,
    name: "Library",
    type: "library",
    location: "/",
    here: ["collection"],
    below: ["card"],
    ...overrides,
  });

type SetupOpts = {
  collections?: Collection[];
};

export const setup = async ({
  collections = [createLibraryCollection()],
}: SetupOpts = {}) => {
  const settings = {
    "expand-library-in-nav": true,
    "token-features": createMockTokenFeatures({ library: true }),
  };
  const state: State = createMockState({
    settings: mockSettings(settings),
    currentUser: createMockUser({ is_superuser: true }),
  });
  setupEnterpriseOnlyPlugin("library");

  const libraryCollection = collections.find(
    (collection) => collection.type === "library",
  );

  setupSettingsEndpoints([]);
  setupCollectionsEndpoints({ collections });
  setupCollectionTreeItemsEndpoints(collections);
  setupLibraryEndpoints({
    hasLibrary: libraryCollection != null,
    library: libraryCollection && {
      id: Number(libraryCollection.id),
      name: libraryCollection.name,
      here: libraryCollection.here,
      below: libraryCollection.below,
    },
  });

  const result = renderWithProviders(
    <Route path="/" element={<LibrarySection />} />,
    {
      storeInitialState: state,
      withRouter: true,
      withDND: true,
    },
  );
  await waitForRequestsToSettle();
  return result;
};
