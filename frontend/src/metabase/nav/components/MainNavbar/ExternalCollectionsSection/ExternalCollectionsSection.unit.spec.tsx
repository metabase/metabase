import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionTreeEndpoint,
  setupCollectionsEndpoints,
  setupGetCollectionEndpoint,
  setupNamespacedRootCollectionEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { Route } from "metabase/router";
import type { Collection, User } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItemFromCollection,
  createMockTokenFeatures,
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

const createTenantsSettings = () =>
  mockSettings({
    "use-tenants": true,
    "token-features": createMockTokenFeatures({ tenants: true }),
  });

type SetupOpts = {
  isAdmin?: boolean;
  tenantCollections?: Collection[];
  currentUser?: User;
  canWriteToSharedCollectionRoot?: boolean;
  canAccessTenantSpecificCollections?: boolean;
};

const setup = async ({
  isAdmin = false,
  tenantCollections = MOCK_TENANT_COLLECTIONS,
  currentUser = createMockUser({ is_superuser: isAdmin }),
  canWriteToSharedCollectionRoot = false,
  canAccessTenantSpecificCollections = isAdmin,
}: SetupOpts = {}) => {
  const settings = createTenantsSettings();

  setupNamespacedRootCollectionEndpoints({
    rootCollection: createMockCollection({
      id: "root",
      name: "Root shared collection",
      namespace: "shared-tenant-collection",
      can_write: canWriteToSharedCollectionRoot,
    }),
    rootCollectionItems: [],
    namespaceRootItems: {
      "shared-tenant-collection": tenantCollections.map((collection) =>
        createMockCollectionItemFromCollection(collection),
      ),
    },
    forbiddenNamespaces: canAccessTenantSpecificCollections
      ? []
      : ["tenant-specific"],
  });
  setupCollectionsEndpoints({ collections: tenantCollections });
  setupEnterpriseOnlyPlugin("tenants");

  renderWithProviders(
    <Route path="/" element={<ExternalCollectionsSection />} />,
    {
      withRouter: true,
      withDND: true,
      storeInitialState: createMockState({ settings, currentUser }),
    },
  );

  await waitForRequestsToSettle();
};

describe("MainNavSharedCollections > create shared tenant collection button", () => {
  it("shows the create button if the user can write to root collection", async () => {
    await setup({ canWriteToSharedCollectionRoot: true });
    await screen.findByText("External collections");

    expect(screen.getByRole("button", { name: /add/i })).toBeInTheDocument();
  });

  it("hides the create button for non-admin users", async () => {
    await setup({ isAdmin: false });
    await screen.findByText("External collections");

    expect(
      screen.queryByRole("button", { name: /add/i }),
    ).not.toBeInTheDocument();
  });
});

describe("MainNavSharedCollections > new shared collection modal", () => {
  it("hides the authority level picker when creating a shared tenant collection", async () => {
    await setup({ isAdmin: true, canWriteToSharedCollectionRoot: true });
    await screen.findByText("External collections");

    // Mock the initial collection fetch that CreateCollectionForm makes
    setupGetCollectionEndpoint(MOCK_TENANT_COLLECTIONS[0]);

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
});

describe("MainNavSharedCollections > section visibility", () => {
  it("shows the section if they can write to root collection", async () => {
    await setup({
      canWriteToSharedCollectionRoot: true,
      tenantCollections: [],
    });

    expect(await screen.findByText("External collections")).toBeInTheDocument();
  });

  it("shows the section for non-admins when some collections exist", async () => {
    await setup({ isAdmin: false, tenantCollections: MOCK_TENANT_COLLECTIONS });

    expect(await screen.findByText("External collections")).toBeInTheDocument();
  });

  it("hides the section for non-admins when there are no collections", async () => {
    await setup({
      isAdmin: false,
      tenantCollections: [],
      canWriteToSharedCollectionRoot: false,
    });

    expect(screen.queryByText("External collections")).not.toBeInTheDocument();
  });

  it("hides the section for non-admins when collections exist but are filtered out by permissions", async () => {
    const settings = createTenantsSettings();
    const currentUser = createMockUser({ is_superuser: false });

    // Root collection endpoint - user cannot write
    setupNamespacedRootCollectionEndpoints({
      rootCollection: createMockCollection({
        id: "root",
        name: "Root shared collection",
        namespace: "shared-tenant-collection",
        can_write: false,
      }),
      rootCollectionItems: [],
      namespaceRootItems: { "shared-tenant-collection": [] },
      forbiddenNamespaces: ["tenant-specific"],
    });

    // Tree endpoint returns an empty array as it is filtered by permissions
    setupCollectionTreeEndpoint([]);

    // List endpoint has some collections (exists in the DB)
    setupCollectionsEndpoints({ collections: MOCK_TENANT_COLLECTIONS });

    setupEnterpriseOnlyPlugin("tenants");

    renderWithProviders(
      <Route path="/" element={<ExternalCollectionsSection />} />,
      {
        withRouter: true,
        withDND: true,
        storeInitialState: createMockState({ settings, currentUser }),
      },
    );
    await waitForRequestsToSettle();

    expect(screen.queryByText("External collections")).not.toBeInTheDocument();
  });
});
