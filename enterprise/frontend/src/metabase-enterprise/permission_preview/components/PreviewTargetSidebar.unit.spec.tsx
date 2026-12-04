import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGroupsEndpoint,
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
import {
  createMockGroup,
  createMockTenant,
  createMockUser,
} from "metabase-types/api/mocks";

import { PreviewTargetSidebar } from "./PreviewTargetSidebar";
import type { PreviewTarget } from "./types";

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
];

const GROUPS = [
  createMockGroup({
    id: 1,
    name: "All Users",
    magic_group_type: "all-internal-users",
    member_count: 5,
  }),
  createMockGroup({
    id: 2,
    name: "Administrators",
    magic_group_type: "admin",
    member_count: 1,
  }),
  createMockGroup({
    id: 3,
    name: "All tenant users",
    magic_group_type: "all-external-users",
    is_tenant_group: true,
  }),
  createMockGroup({
    id: 4,
    name: "Accounting",
    magic_group_type: null,
    member_count: 1,
  }),
  createMockGroup({
    id: 5,
    name: "Acme staff",
    magic_group_type: null,
    is_tenant_group: true,
    member_count: 0,
  }),
];

interface SetupOpts {
  users?: User[];
  selectedUser?: User;
}

function setup({ users = USERS, selectedUser }: SetupOpts = {}) {
  setupUsersEndpoints(users);
  setupTenantEntpoints([ACME]);
  setupGroupsEndpoint(GROUPS);
  const onSelect = jest.fn<void, [PreviewTarget]>();

  renderWithProviders(
    <PreviewTargetSidebar
      initialKind="user"
      target={selectedUser ? { kind: "user", user: selectedUser } : null}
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

function getRowTexts() {
  return screen.getAllByRole("listitem").map((row) => row.textContent);
}

describe("PreviewTargetSidebar", () => {
  it("asks for every user and lists those who can be previewed under their headings, with their emails, never admins or tenant users who can't sign in", async () => {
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
    expect(screen.queryByText("Lost Tenant")).not.toBeInTheDocument();
    const userListUrl = fetchMock.callHistory.lastCall("path:/api/user")?.url;
    expect(userListUrl).toContain("tenancy=all");
    // The server leaves deactivated users out unless it's asked for them.
    expect(userListUrl).not.toMatch(/status=|include_deactivated=/);
  });

  it("leaves 8px under each section title, as core's side sheet card titles do", async () => {
    setup();

    expect(await screen.findByText("Internal users")).toHaveStyle({
      paddingBottom: "var(--mantine-spacing-sm)",
    });
  });

  it("marks and scrolls to the selected person, and picks another with the keyboard", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    const { onSelect } = setup({ selectedUser: USERS[0] });

    const selected = await screen.findByRole("button", { name: "Sandy Sales" });
    expect(selected).toHaveAttribute("aria-current", "true");
    expect(scrollIntoView.mock.contexts).toEqual([selected]);

    screen.getByRole("button", { name: "Tina Tenant" }).focus();
    await userEvent.keyboard("{Enter}");

    expect(onSelect).toHaveBeenCalledTimes(1);
    expect(onSelect).toHaveBeenCalledWith({ kind: "user", user: USERS[1] });
  });

  it("scrolls to the selected person again when a search that emptied their section is cleared", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    setup({ selectedUser: USERS[0] });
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

  it("lists the internal groups that can be previewed, built-in ones first, with member counts, never tenant groups, and searches them by name", async () => {
    setup();

    await userEvent.click(screen.getByRole("radio", { name: "Group" }));

    expect(await screen.findByText("All Users")).toBeInTheDocument();
    expect(
      screen.getByText("Previews a stand-in member, not a real user."),
    ).toBeInTheDocument();
    expect(getRowTexts()).toEqual(["All Users5 members", "Accounting1 member"]);

    await userEvent.type(
      screen.getByLabelText("Search for a group"),
      "account",
    );

    expect(getRowTexts()).toEqual(["Accounting1 member"]);
  });
});
