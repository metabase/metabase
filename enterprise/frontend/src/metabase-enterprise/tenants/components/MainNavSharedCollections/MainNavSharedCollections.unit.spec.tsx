import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCollectionsEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { Collection } from "metabase-types/api";
import { createMockCollection, createMockUser } from "metabase-types/api/mocks";

import { MainNavSharedCollections } from "./MainNavSharedCollections";

const MOCK_TENANT_COLLECTIONS = [
  createMockCollection({
    id: 1,
    name: "Tenant Collection 1",
    namespace: "shared-tenant-collection",
  }),
];

const setup = ({
  isAdmin = false,
  tenantCollections = MOCK_TENANT_COLLECTIONS,
  currentUser = createMockUser({ is_superuser: isAdmin }),
  canWriteToSharedCollectionRoot = false,
  canAccessTenantSpecificCollections = isAdmin,
}: {
  isAdmin?: boolean;
  tenantCollections?: Collection[];
  currentUser?: ReturnType<typeof createMockUser>;
  canWriteToSharedCollectionRoot?: boolean;
  canAccessTenantSpecificCollections?: boolean;
} = {}) => {
  const settings = mockSettings({ "use-tenants": true });

  setupCollectionsEndpoints({
    collections: tenantCollections,
    rootCollection: createMockCollection({
      id: "root",
      name: "Root shared collection",
      namespace: "shared-tenant-collection",
      can_write: canWriteToSharedCollectionRoot,
    }),
  });

  renderWithProviders(
    <Route
      path="/"
      element={
        <MainNavSharedCollections
          canAccessTenantSpecificCollections={
            canAccessTenantSpecificCollections
          }
          canCreateSharedCollection={canWriteToSharedCollectionRoot}
          sharedTenantCollections={tenantCollections}
        />
      }
    />,
    {
      withRouter: true,
      storeInitialState: createMockState({ settings, currentUser }),
    },
  );
};

describe("MainNavSharedCollections > create shared tenant collection button", () => {
  it("shows the create button if the user can write to root collection", async () => {
    setup({ canWriteToSharedCollectionRoot: true });
    await screen.findByRole("tree", { name: "tenant-collection-tree" });

    expect(
      screen.getByRole("button", { name: /New collection/ }),
    ).toBeInTheDocument();
  });

  it("hides the create button for non-admin users", async () => {
    setup({ isAdmin: false });
    await screen.findByRole("tree", { name: "tenant-collection-tree" });

    expect(
      screen.queryByRole("button", { name: /New collection/ }),
    ).not.toBeInTheDocument();
  });
});

describe("MainNavSharedCollections > new shared collection modal", () => {
  it("hides the authority level picker when creating a shared tenant collection", async () => {
    setup({ isAdmin: true, canWriteToSharedCollectionRoot: true });
    await screen.findByRole("tree", { name: "tenant-collection-tree" });

    // Mock the initial collection fetch that CreateCollectionForm makes
    fetchMock.get("path:/api/collection/1", MOCK_TENANT_COLLECTIONS[0]);

    const addButton = screen.getByRole("button", { name: /New collection/ });
    await userEvent.click(addButton);

    expect(
      await screen.findByText("New shared collection"),
    ).toBeInTheDocument();

    // Assert that the Collection type field is not present
    expect(screen.queryByText(/Collection type/i)).not.toBeInTheDocument();
    expect(screen.queryByText("Regular")).not.toBeInTheDocument();
    expect(screen.queryByText("Official")).not.toBeInTheDocument();
  });
});

describe("MainNavSharedCollections > section visibility", () => {
  it("shows the section if they can write to root collection", async () => {
    setup({ canWriteToSharedCollectionRoot: true, tenantCollections: [] });

    expect(
      await screen.findByRole("button", { name: /New collection/ }),
    ).toBeInTheDocument();
  });

  it("shows the section for non-admins when some collections exist", async () => {
    setup({ isAdmin: false, tenantCollections: MOCK_TENANT_COLLECTIONS });

    expect(
      await screen.findByRole("tree", { name: "tenant-collection-tree" }),
    ).toBeInTheDocument();
  });

  it("hides the section for non-admins when there are no collections", () => {
    setup({
      isAdmin: false,
      tenantCollections: [],
      canWriteToSharedCollectionRoot: false,
    });

    expect(
      screen.queryByRole("button", { name: /New collection/ }),
    ).not.toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("hides the section for non-admins when collections exist but are filtered out by permissions", () => {
    const settings = mockSettings({ "use-tenants": true });
    const currentUser = createMockUser({ is_superuser: false });

    // List endpoint has some collections (exists in the DB)
    fetchMock.get("path:/api/collection", () => MOCK_TENANT_COLLECTIONS);

    // Tree endpoint returns an empty array as it is filtered by permissions
    fetchMock.get("path:/api/collection/tree", () => []);

    // Root collection endpoint - user cannot write
    fetchMock.get("path:/api/collection/root", (call) => {
      const url = new URL(call.url);

      if (url.searchParams.get("namespace") === "shared-tenant-collection") {
        return createMockCollection({
          id: "root",
          name: "Root shared collection",
          namespace: "shared-tenant-collection",
          can_write: false,
        });
      }

      return 404;
    });

    renderWithProviders(
      <MainNavSharedCollections
        canAccessTenantSpecificCollections={false}
        canCreateSharedCollection={false}
        sharedTenantCollections={[]}
      />,
      {
        storeInitialState: createMockState({ settings, currentUser }),
      },
    );

    expect(
      screen.queryByRole("button", { name: /New collection/ }),
    ).not.toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
