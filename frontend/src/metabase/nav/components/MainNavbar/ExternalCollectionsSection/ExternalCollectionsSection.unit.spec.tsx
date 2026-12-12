import userEvent from "@testing-library/user-event";

import {
  setupCreateCollectionEndpointWithError,
  setupGetCollectionEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import {
  createMockCollection,
  createMockCollectionItemFromCollection,
  createMockUser,
} from "metabase-types/api/mocks";

import { ExternalCollectionsSection } from "./ExternalCollectionsSection";

const MOCK_TENANT_COLLECTIONS = [
  createMockCollection({
    id: 1,
    name: "Tenant Collection 1",
    namespace: "shared-tenant-collection",
  }),
];

type SetupOpts = {
  isAdmin?: boolean;
  hasExternalCollections?: boolean;
  canCreateSharedCollection?: boolean;
  canAccessTenantSpecificCollections?: boolean;
};

const setup = ({
  isAdmin = false,
  hasExternalCollections = true,
  canCreateSharedCollection = false,
  canAccessTenantSpecificCollections = isAdmin,
}: SetupOpts = {}) => {
  renderWithProviders(
    <Route
      path="/"
      element={
        <ExternalCollectionsSection
          hasExternalCollections={hasExternalCollections}
          sharedTenantCollections={MOCK_TENANT_COLLECTIONS.map((collection) =>
            createMockCollectionItemFromCollection(collection),
          )}
          canCreateSharedCollection={canCreateSharedCollection}
          canAccessTenantSpecificCollections={
            canAccessTenantSpecificCollections
          }
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      withRouter: true,
      withDND: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
};

describe("ExternalCollectionsSection > create shared tenant collection button", () => {
  it("shows create button when user can create shared collection", async () => {
    setup({ canCreateSharedCollection: true });
    await screen.findByText("External collections");

    expect(screen.getByRole("button", { name: /add/i })).toBeInTheDocument();
  });

  it("hides create button when user cannot create shared collection", async () => {
    setup({ canCreateSharedCollection: false });
    await screen.findByText("External collections");

    expect(
      screen.queryByRole("button", { name: /add/i }),
    ).not.toBeInTheDocument();
  });
});

describe("ExternalCollectionsSection > new shared collection modal", () => {
  it("hides the authority level picker when creating a shared tenant collection", async () => {
    setup({ isAdmin: true, canCreateSharedCollection: true });
    await screen.findByText("External collections");

    // Mock the initial collection fetch that CreateCollectionForm makes
    setupGetCollectionEndpoint(MOCK_TENANT_COLLECTIONS[0]);
    setupGetCollectionEndpoint(createMockCollection(ROOT_COLLECTION));

    const addButton = screen.getByRole("button", { name: /add/i });
    await userEvent.click(addButton);

    expect(
      await screen.findByText("New shared collection"),
    ).toBeInTheDocument();

    // Assert that the Collection type field is not present
    expect(screen.queryByText(/Collection type/i)).not.toBeInTheDocument();
    expect(screen.queryByText("Regular")).not.toBeInTheDocument();
    expect(screen.queryByText("Official")).not.toBeInTheDocument();
  });

  it("keeps modal open and shows error when collection fails to be created", async () => {
    setup({ isAdmin: true, canCreateSharedCollection: true });
    await screen.findByText("External collections");
    setupGetCollectionEndpoint(MOCK_TENANT_COLLECTIONS[0]);
    setupGetCollectionEndpoint(createMockCollection(ROOT_COLLECTION));
    setupCreateCollectionEndpointWithError({ error: "Name is already taken" });

    await userEvent.click(screen.getByRole("button", { name: /add/i }));
    await userEvent.type(
      await screen.findByLabelText("Name"),
      "Shared collection",
    );
    await userEvent.click(screen.getByRole("button", { name: "Create" }));

    expect(
      await screen.findByText("Name is already taken"),
    ).toBeInTheDocument();
    expect(screen.getByText("New shared collection")).toBeInTheDocument();
  });
});

describe("ExternalCollectionsSection > section visibility", () => {
  it("shows section and its collections when there are external collections", async () => {
    setup({ hasExternalCollections: true });

    expect(await screen.findByText("External collections")).toBeInTheDocument();
    expect(
      screen.getByText(MOCK_TENANT_COLLECTIONS[0].name),
    ).toBeInTheDocument();
  });

  it("hides section when there are no external collections", () => {
    setup({ hasExternalCollections: false });

    expect(screen.queryByText("External collections")).not.toBeInTheDocument();
  });

  it("shows tenant collections link when user can access tenant-specific collections", async () => {
    setup({ canAccessTenantSpecificCollections: true });

    expect(
      await screen.findByRole("link", { name: /Tenant collections/ }),
    ).toBeInTheDocument();
  });

  it("hides tenant collections link when user cannot access tenant-specific collections", async () => {
    setup({ canAccessTenantSpecificCollections: false });

    await screen.findByText("External collections");
    expect(
      screen.queryByRole("link", { name: /Tenant collections/ }),
    ).not.toBeInTheDocument();
  });
});
