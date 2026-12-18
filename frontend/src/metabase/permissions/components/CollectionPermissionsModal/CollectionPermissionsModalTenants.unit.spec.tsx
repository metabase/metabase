import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionPermissionsGraphEndpoint,
  setupCollectionsEndpoints,
  setupGroupsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { CollectionNamespace } from "metabase-types/api";
import {
  createMockCollection,
  createMockGroup,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { CollectionPermissionsModal } from "./CollectionPermissionsModal";

const ALL_USERS_GROUP = createMockGroup({
  id: 1,
  name: "All Users",
  magic_group_type: "all-internal-users",
});

const ADMIN_GROUP = createMockGroup({
  id: 2,
  name: "Administrators",
  magic_group_type: "admin",
});

const ALL_TENANT_USERS_GROUP = createMockGroup({
  id: 3,
  name: "All tenant users",
  magic_group_type: "all-external-users",
  is_tenant_group: true,
});

const TENANT_GROUP = createMockGroup({
  id: 4,
  name: "Partners",
  magic_group_type: null,
  is_tenant_group: true,
});

const SETTINGS_STATE = mockSettings({
  "token-features": createMockTokenFeatures({ tenants: true }),
  "use-tenants": true,
});

// The tenants plugin registers its permission slots once, for the whole file.
beforeAll(() => {
  setupEnterprisePlugins();
});

interface SetupOpts {
  namespace: CollectionNamespace;
}

function setup({ namespace }: SetupOpts) {
  setupGroupsEndpoint([
    ALL_USERS_GROUP,
    ADMIN_GROUP,
    ALL_TENANT_USERS_GROUP,
    TENANT_GROUP,
  ]);
  setupCollectionsEndpoints({
    collections: [
      createMockCollection({ id: "root", name: "Root", namespace }),
    ],
  });
  setupCollectionPermissionsGraphEndpoint({
    revision: 1,
    groups: {
      [ALL_USERS_GROUP.id]: { root: "read" },
      [ADMIN_GROUP.id]: { root: "write" },
    },
  });
  renderWithProviders(
    <CollectionPermissionsModal
      params={{ slug: "root" }}
      namespace={namespace}
      onClose={jest.fn()}
    />,
    { storeInitialState: createMockState({ settings: SETTINGS_STATE }) },
  );
}

async function findPermissionSelect(groupName: string) {
  const row = await screen.findByRole("row", {
    name: `${groupName} permissions`,
  });
  return within(row).getByTestId("permissions-select");
}

describe("CollectionPermissionsModal with tenants", () => {
  it("should let tenant groups view data actions, so data apps run them for tenant users", async () => {
    setup({ namespace: "data-actions" });

    for (const group of [ALL_TENANT_USERS_GROUP, TENANT_GROUP]) {
      const select = await findPermissionSelect(group.name);
      expect(select).toHaveTextContent("No access");
      expect(select).not.toHaveAttribute("aria-disabled", "true");

      await userEvent.click(select);
      expect(
        within(screen.getByRole("listbox"))
          .getAllByRole("option")
          .map((option) => option.textContent),
      ).toEqual(["View"]);
      await userEvent.keyboard("{Escape}");
    }
  });

  it("should keep tenant groups out of other collections", async () => {
    setup({ namespace: null });

    expect(await findPermissionSelect(ALL_USERS_GROUP.name)).toBeEnabled();
    for (const group of [ALL_TENANT_USERS_GROUP, TENANT_GROUP]) {
      expect(
        screen.queryByRole("row", { name: `${group.name} permissions` }),
      ).not.toBeInTheDocument();
    }
  });
});
