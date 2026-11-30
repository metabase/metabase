import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { Tenant, User } from "metabase-types/api";
import { createMockTenant, createMockUser } from "metabase-types/api/mocks";

import { PreviewSidebar } from "./PreviewSidebar";

const ACME = createMockTenant({ id: 8, name: "Acme" });
const BETA = createMockTenant({ id: 9, name: "Beta" });

const USERS = [
  createMockUser({
    id: 2,
    common_name: "Sandy Sales",
    email: "sandy@example.com",
  }),
  createMockUser({
    id: 3,
    common_name: "Tina Tenant",
    email: "tina@acme.example",
    tenant_id: ACME.id,
  }),
  createMockUser({
    id: 4,
    common_name: "Ada Admin",
    email: "ada@example.com",
    is_superuser: true,
  }),
  createMockUser({
    id: 5,
    common_name: "Gone Person",
    email: "gone@example.com",
    is_active: false,
  }),
];

interface SetupOpts {
  users?: User[];
  tenants?: Tenant[];
  hasTenants?: boolean;
}

function setup({
  users = USERS,
  tenants = [ACME],
  hasTenants = true,
}: SetupOpts = {}) {
  setupUsersEndpoints(users);
  setupTenantEntpoints(tenants);
  const onSelect = jest.fn();

  renderWithProviders(
    <PreviewSidebar selectedUserId={undefined} onSelect={onSelect} />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "use-tenants": hasTenants }),
      }),
    },
  );

  return { onSelect };
}

describe("PreviewSidebar", () => {
  it("asks for every user and lists those who can be previewed under their headings, with their emails, never admins, deactivated users or tenant users who can't sign in", async () => {
    setup({
      users: [
        ...USERS,
        createMockUser({
          id: 6,
          common_name: "Lost Tenant",
          email: "lost@beta.example",
          tenant_id: BETA.id,
        }),
      ],
    });

    expect(await screen.findByText("Internal users")).toBeInTheDocument();
    expect(screen.getByText("Tenant users")).toBeInTheDocument();
    expect(screen.getByText("Sandy Sales")).toBeInTheDocument();
    expect(screen.getByText("sandy@example.com")).toBeInTheDocument();
    expect(screen.getByText("Tina Tenant")).toBeInTheDocument();
    expect(screen.getByText("Acme · tina@acme.example")).toBeInTheDocument();
    expect(screen.queryByText("Ada Admin")).not.toBeInTheDocument();
    expect(screen.queryByText("Gone Person")).not.toBeInTheDocument();
    expect(screen.queryByText("Lost Tenant")).not.toBeInTheDocument();
    expect(fetchMock.callHistory.lastCall("path:/api/user")?.url).toContain(
      "tenancy=all",
    );
  });

  it("shows no headings, and no tenant users, on an instance that doesn't use tenants", async () => {
    setup({ hasTenants: false });

    expect(await screen.findByText("Sandy Sales")).toBeInTheDocument();
    expect(screen.queryByText("Internal users")).not.toBeInTheDocument();
    expect(screen.queryByText("Tenant users")).not.toBeInTheDocument();
    expect(screen.queryByText("Tina Tenant")).not.toBeInTheDocument();
  });

  it("searches on the server as the admin types", async () => {
    setup();
    await screen.findByText("Sandy Sales");

    await userEvent.type(screen.getByLabelText("Search for a user"), "sand");

    await waitFor(() =>
      expect(fetchMock.callHistory.lastCall("path:/api/user")?.url).toContain(
        "query=sand",
      ),
    );
  });

  it("says no results were found when everyone found can't be previewed", async () => {
    setup({ users: [USERS[2], USERS[3]] });

    expect(await screen.findByText("No results found")).toBeInTheDocument();
  });

  it("says who can be previewed couldn't be loaded when the users fail to load", async () => {
    setupTenantEntpoints([ACME]);
    fetchMock.get("path:/api/user", 500);
    renderWithProviders(
      <PreviewSidebar selectedUserId={undefined} onSelect={jest.fn()} />,
      {
        storeInitialState: createMockState({
          settings: mockSettings({ "use-tenants": true }),
        }),
      },
    );

    expect(
      await screen.findByText("Couldn't load who can be previewed"),
    ).toBeInTheDocument();
  });

  it("picks a focused user with Enter", async () => {
    const { onSelect } = setup();
    await screen.findByText("Sandy Sales");

    screen.getByRole("menuitem", { name: "Sandy Sales" }).focus();
    await userEvent.keyboard("{Enter}");

    expect(onSelect).toHaveBeenCalledTimes(1);
    expect(onSelect).toHaveBeenCalledWith(USERS[0]);
  });
});
