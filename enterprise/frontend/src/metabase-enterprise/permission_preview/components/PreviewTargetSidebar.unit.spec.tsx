import fetchMock from "fetch-mock";

import {
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { User } from "metabase-types/api";
import { createMockTenant, createMockUser } from "metabase-types/api/mocks";

import { PreviewTargetSidebar } from "./PreviewTargetSidebar";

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
}

function setup({ users = USERS }: SetupOpts = {}) {
  setupUsersEndpoints(users);
  setupTenantEntpoints([ACME]);

  renderWithProviders(
    <PreviewTargetSidebar
      selectedUserId={undefined}
      onSelect={jest.fn<void, [User]>()}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "use-tenants": true }),
      }),
    },
  );
}

describe("PreviewTargetSidebar", () => {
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
});
