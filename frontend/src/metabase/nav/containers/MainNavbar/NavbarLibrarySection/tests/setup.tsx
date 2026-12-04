import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionsEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders } from "__support__/ui";
import type { State } from "metabase/redux/store";
import { Route } from "metabase/router";
import type { Collection } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { NavbarLibrarySection } from "../NavbarLibrarySection";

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
    here: ["card"],
    below: ["card"],
    ...overrides,
  });
export const setup = ({
  collections = [createLibraryCollection()],
}: {
  collections?: Collection[];
} = {}) => {
  const settings = {
    "expand-library-in-nav": true,
    "token-features": createMockTokenFeatures({ library: true }),
  };
  const state: State = createMockState({
    settings: mockSettings(settings),
    currentUser: createMockUser({ is_superuser: true }),
  });
  setupEnterpriseOnlyPlugin("library");

  setupSettingsEndpoints([]);
  setupCollectionsEndpoints({ collections });

  return renderWithProviders(
    <Route
      path="/"
      element={
        <NavbarLibrarySection
          collections={collections}
          selectedId={undefined}
          onItemSelect={jest.fn()}
        />
      }
    />,
    {
      storeInitialState: state,
      withRouter: true,
      withDND: true,
    },
  );
};
