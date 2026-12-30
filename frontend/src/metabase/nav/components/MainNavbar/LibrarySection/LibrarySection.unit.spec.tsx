import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupCollectionItemsByIdEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { Route } from "metabase/router";
import type { CollectionId, CollectionItem } from "metabase-types/api";
import {
  createMockCollectionItem,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { LibrarySection } from "./LibrarySection";

const createLibraryChildCollection = (
  overrides: Partial<CollectionItem> = {},
): CollectionItem =>
  createMockCollectionItem({
    id: 10,
    name: "Metrics",
    model: "collection",
    type: "library-metrics",
    is_library_root: true,
    location: "/1/",
    here: ["card"],
    below: ["card"],
    ...overrides,
  });

type SetupOpts = {
  libraryCollections?: CollectionItem[];
  childCollections?: Map<CollectionId, CollectionItem[]>;
};

async function setup({
  libraryCollections = [createLibraryChildCollection()],
  childCollections = new Map(),
}: SetupOpts = {}) {
  setupEnterpriseOnlyPlugin("library");
  setupCollectionItemsByIdEndpoints(
    (collectionId) => childCollections.get(collectionId) ?? [],
  );

  renderWithProviders(
    <Route
      path="/"
      element={
        <LibrarySection
          libraryCollections={libraryCollections}
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "expand-library-in-nav": true,
          "token-features": createMockTokenFeatures({ library: true }),
        }),
        currentUser: createMockUser({ is_superuser: true }),
      }),
      withRouter: true,
      withDND: true,
    },
  );
  await waitForRequestsToSettle();
}

describe("LibrarySection", () => {
  it("should render library subcollections", async () => {
    await setup({
      libraryCollections: [createLibraryChildCollection({ name: "Metrics" })],
    });

    expect(
      screen.getByRole("treeitem", { name: "Metrics" }),
    ).toBeInTheDocument();
  });

  it("should expand library collections to their children with content", async () => {
    const dataCollection = createLibraryChildCollection({
      id: 10,
      name: "Data",
      type: "library-data",
      here: undefined,
      below: ["table"],
    });
    await setup({
      libraryCollections: [dataCollection],
      childCollections: new Map([
        [
          dataCollection.id,
          [
            createLibraryChildCollection({
              id: 12,
              name: "Sales",
              type: "library-data",
              is_library_root: false,
              location: "/1/10/",
              here: ["table"],
              below: undefined,
            }),
            createLibraryChildCollection({
              id: 13,
              name: "Empty",
              type: "library-data",
              is_library_root: false,
              location: "/1/10/",
              here: undefined,
              below: undefined,
            }),
          ],
        ],
      ]),
    });

    await userEvent.click(
      within(screen.getByRole("treeitem", { name: "Data" })).getByRole(
        "button",
        { name: "Expand" },
      ),
    );

    expect(
      await screen.findByRole("treeitem", { name: "Sales" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("treeitem", { name: "Empty" }),
    ).not.toBeInTheDocument();
  });

  it("should not expand library collections without content below", async () => {
    await setup({
      libraryCollections: [
        createLibraryChildCollection({
          id: 10,
          name: "Data",
          type: "library-data",
          here: ["collection", "table"],
          below: undefined,
        }),
      ],
    });

    expect(
      within(screen.getByRole("treeitem", { name: "Data" })).queryByRole(
        "button",
        { name: "Expand" },
      ),
    ).not.toBeInTheDocument();
  });

  it("should not render without library collections", async () => {
    await setup({ libraryCollections: [] });

    expect(
      screen.queryByRole("section", { name: "Library" }),
    ).not.toBeInTheDocument();
  });
});
