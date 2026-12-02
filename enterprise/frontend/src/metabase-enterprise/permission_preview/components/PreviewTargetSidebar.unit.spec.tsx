import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitForElementToBeRemoved,
} from "__support__/ui";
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
  selectedUserId?: User["id"];
}

function setup({ users = USERS, selectedUserId }: SetupOpts = {}) {
  setupUsersEndpoints(users);
  setupTenantEntpoints([ACME]);
  const onSelect = jest.fn<void, [User]>();

  renderWithProviders(
    <PreviewTargetSidebar
      selectedUserId={selectedUserId}
      onSelect={onSelect}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "use-tenants": true }),
      }),
    },
  );

  return { onSelect };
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

  it("marks and scrolls to the selected person, and picks another with the keyboard", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    const { onSelect } = setup({ selectedUserId: 2 });

    const selected = await screen.findByRole("button", { name: "Sandy Sales" });
    expect(selected).toHaveAttribute("aria-current", "true");
    expect(scrollIntoView.mock.contexts).toEqual([selected]);

    screen.getByRole("button", { name: "Tina Tenant" }).focus();
    await userEvent.keyboard("{Enter}");

    expect(onSelect).toHaveBeenCalledTimes(1);
    expect(onSelect.mock.calls[0][0].common_name).toBe("Tina Tenant");
  });

  it("scrolls to the selected person again when a search that emptied their section is cleared", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    setup({ selectedUserId: 2 });
    await screen.findByRole("button", { name: "Sandy Sales" });

    fetchMock.removeRoutes();
    setupUsersEndpoints([USERS[1]]);
    setupTenantEntpoints([ACME]);
    const search = screen.getByRole("textbox", { name: "Search for a user" });
    await userEvent.type(search, "Tina");
    await waitForElementToBeRemoved(() => screen.queryByText("Sandy Sales"));

    fetchMock.removeRoutes();
    setupUsersEndpoints(USERS);
    setupTenantEntpoints([ACME]);
    await userEvent.clear(search);

    const selected = await screen.findByRole("button", { name: "Sandy Sales" });
    expect(scrollIntoView.mock.contexts.at(-1)).toBe(selected);
  });
});
