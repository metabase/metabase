import fetchMock from "fetch-mock";

import {
  setupGroupsEndpoint,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import type { Group, UserListResult } from "metabase-types/api";
import {
  createMockGroup,
  createMockTokenFeatures,
  createMockUserListResult,
} from "metabase-types/api/mocks";

import { useFilterOptions } from "./useFilterOptions";

type SetupOpts = {
  tenantsEnabled: boolean;
  groups: Partial<Group>[];
  users?: UserListResult[];
  tenantUsers?: UserListResult[];
};

const setup = ({
  tenantsEnabled,
  groups,
  users = [],
  tenantUsers = [],
}: SetupOpts) => {
  setupUsersEndpoints(users, { tenantUsers });
  setupGroupsEndpoint(groups.map(createMockGroup));
  fetchMock.get("path:/api/ee/tenant", { data: [] });

  return renderHookWithProviders(
    () =>
      useFilterOptions({ date: null, user: null, group: null, tenant: null }),
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "use-tenants": tenantsEnabled,
          "token-features": createMockTokenFeatures({
            tenants: tenantsEnabled,
          }),
        }),
      }),
    },
  );
};

describe("useFilterOptions", () => {
  it("shows All groups, All internal/external users when tenants enabled", async () => {
    const { result } = setup({
      tenantsEnabled: true,
      groups: [
        {
          id: 1,
          name: "All internal users",
          magic_group_type: "all-internal-users",
        },
        {
          id: 4,
          name: "All external users",
          magic_group_type: "all-external-users",
        },
      ],
    });

    await waitFor(() => {
      const labels = result.current.groupOptions.map((o) => o.label);
      expect(labels).toEqual(
        expect.arrayContaining([
          "All groups",
          "All internal users",
          "All external users",
        ]),
      );
    });
  });

  it("renames All Users to All groups when tenants disabled", async () => {
    const { result } = setup({
      tenantsEnabled: false,
      groups: [
        { id: 1, name: "All Users", magic_group_type: "all-internal-users" },
        { id: 2, name: "Admins", magic_group_type: "admin" },
      ],
    });

    await waitFor(() => {
      expect(result.current.groupOptions.length).toBeGreaterThan(0);
    });

    const labels = result.current.groupOptions.map((o) => o.label);
    expect(labels).toContain("All groups");
    expect(labels).not.toContain("All Users");
  });

  it("offers tenant users as well as internal ones in the user filter", async () => {
    const { result } = setup({
      tenantsEnabled: true,
      groups: [],
      users: [
        createMockUserListResult({
          id: 1,
          first_name: "Ada",
          last_name: "Lovelace",
        }),
      ],
      tenantUsers: [
        createMockUserListResult({
          id: 2,
          first_name: "Tina",
          last_name: "Tenant",
        }),
      ],
    });

    await waitFor(() => {
      expect(result.current.userOptions).toEqual([
        { value: "1", label: "Ada Lovelace" },
        { value: "2", label: "Tina Tenant" },
      ]);
    });
  });
});
