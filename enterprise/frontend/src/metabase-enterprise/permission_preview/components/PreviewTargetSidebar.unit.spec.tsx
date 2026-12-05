import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGroupsEndpoint,
  setupPreviewableUsersEndpoint,
  setupTenantEntpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitForElementToBeRemoved,
  within,
} from "__support__/ui";
import type { User } from "metabase-types/api";
import {
  createMockGroup,
  createMockTenant,
  createMockUser,
} from "metabase-types/api/mocks";

import { type PreviewTab, PreviewTargetSidebar } from "./PreviewTargetSidebar";
import type { PreviewTarget } from "./types";

const ACME = createMockTenant({ id: 8, name: "Acme" });

const SANDY_SALES = createMockUser({
  id: 2,
  common_name: "Sandy Sales",
  email: "sandy@example.com",
});
const IAN_INTERNAL = createMockUser({
  id: 4,
  common_name: "Ian Internal",
  email: "ian@example.com",
});
const TINA_TENANT = createMockUser({
  id: 3,
  common_name: "Tina Tenant",
  email: "tina@acme.example",
  tenant_id: ACME.id,
});

const PREVIEWABLE_USERS_PATH = "path:/api/ee/permission_debug/preview/users";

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
  internalUsers?: User[];
  tenantUsers?: User[];
  hasTenants?: boolean;
  initialTab?: PreviewTab;
  selectedUser?: User;
}

function setup({
  internalUsers = [SANDY_SALES, IAN_INTERNAL],
  tenantUsers = [TINA_TENANT],
  hasTenants = true,
  initialTab = "user",
  selectedUser,
}: SetupOpts = {}) {
  setupPreviewableUsersEndpoint({ internalUsers, tenantUsers });
  setupTenantEntpoints([ACME]);
  setupGroupsEndpoint(GROUPS);
  const onSelect = jest.fn<void, [PreviewTarget]>();

  renderWithProviders(
    <PreviewTargetSidebar
      initialTab={initialTab}
      target={selectedUser ? { kind: "user", user: selectedUser } : null}
      onSelect={onSelect}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "use-tenants": hasTenants }),
      }),
    },
  );

  return { onSelect };
}

function createUsers(count: number) {
  return Array.from({ length: count }, (_, index) =>
    createMockUser({ id: 1000 + index, common_name: `Person ${index + 1}` }),
  );
}

function getRowTexts() {
  return screen.getAllByRole("listitem").map((row) => row.textContent);
}

function getPreviewableUsersRequests() {
  return fetchMock.callHistory
    .calls(PREVIEWABLE_USERS_PATH)
    .map((call) => new URL(call.url).searchParams.toString());
}

describe("PreviewTargetSidebar", () => {
  it("offers users, groups and tenant users as tabs", async () => {
    setup();

    expect(
      (await screen.findAllByRole("tab")).map((tab) => tab.textContent),
    ).toEqual(["Users", "Groups", "Tenant users"]);
    expect(screen.getByRole("tab", { name: "Users" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("offers no tenant users tab when tenants are off", async () => {
    setup({ hasTenants: false });

    expect(
      (await screen.findAllByRole("tab")).map((tab) => tab.textContent),
    ).toEqual(["Users", "Groups"]);
  });

  it("lists only internal users on Users, with their emails and no headings", async () => {
    setup();

    expect(await screen.findByText("Sandy Sales")).toBeInTheDocument();
    expect(screen.getByText("sandy@example.com")).toBeInTheDocument();
    expect(screen.queryByText("Tina Tenant")).not.toBeInTheDocument();
    expect(screen.queryByText("Internal users")).not.toBeInTheDocument();
    expect(getPreviewableUsersRequests()).toEqual([
      "tenancy=internal&query=&limit=25&offset=0",
    ]);
    expect(
      screen.queryByRole("navigation", { name: "pagination" }),
    ).not.toBeInTheDocument();
  });

  it("lists only tenant users on Tenant users, with their tenant, and searches for a tenant user", async () => {
    setup();
    await screen.findByText("Sandy Sales");

    await userEvent.click(screen.getByRole("tab", { name: "Tenant users" }));

    expect(await screen.findByText("Tina Tenant")).toBeInTheDocument();
    expect(screen.getByText("Acme · tina@acme.example")).toBeInTheDocument();
    expect(screen.queryByText("Sandy Sales")).not.toBeInTheDocument();
    expect(
      screen.getByRole("textbox", { name: "Search for a tenant user" }),
    ).toBeInTheDocument();
    expect(getPreviewableUsersRequests().at(-1)).toBe(
      "tenancy=external&query=&limit=25&offset=0",
    );
  });

  it("pages the list 25 people at a time, with its total", async () => {
    setup({ internalUsers: createUsers(30) });

    const pager = await screen.findByRole("navigation", { name: "pagination" });
    expect(pager).toHaveTextContent("1 - 25 of 30");

    await userEvent.click(
      within(pager).getByRole("button", { name: "Next page" }),
    );

    expect(
      await screen.findByRole("button", { name: "Person 26" }),
    ).toBeInTheDocument();
    expect(pager).toHaveTextContent("26 - 30 of 30");
    expect(
      screen.queryByRole("button", { name: "Person 1" }),
    ).not.toBeInTheDocument();
    expect(getPreviewableUsersRequests().at(-1)).toBe(
      "tenancy=internal&query=&limit=25&offset=25",
    );
  });

  it("starts again at the first page when the search changes", async () => {
    setup({ internalUsers: createUsers(30) });
    const pager = await screen.findByRole("navigation", { name: "pagination" });
    await userEvent.click(
      within(pager).getByRole("button", { name: "Next page" }),
    );
    expect(
      await screen.findByRole("button", { name: "Person 26" }),
    ).toBeInTheDocument();

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search for a user" }),
      "a",
    );

    expect(
      await screen.findByRole("button", { name: "Person 1" }),
    ).toBeInTheDocument();
    expect(pager).toHaveTextContent("1 - 25 of 30");
    expect(getPreviewableUsersRequests().at(-1)).toBe(
      "tenancy=internal&query=a&limit=25&offset=0",
    );
  });

  it("starts again at the first page when the search is cleared", async () => {
    setup({ internalUsers: createUsers(30) });
    const pager = await screen.findByRole("navigation", { name: "pagination" });
    await userEvent.click(
      within(pager).getByRole("button", { name: "Next page" }),
    );
    expect(
      await screen.findByRole("button", { name: "Person 26" }),
    ).toBeInTheDocument();
    fetchMock.removeRoutes();
    setupPreviewableUsersEndpoint({ internalUsers: [IAN_INTERNAL] });
    const search = screen.getByRole("textbox", { name: "Search for a user" });
    await userEvent.type(search, "Ian");
    expect(
      await screen.findByRole("button", { name: "Ian Internal" }),
    ).toBeInTheDocument();

    await userEvent.clear(search);
    await waitForElementToBeRemoved(() =>
      screen.queryByRole("button", { name: "Ian Internal" }),
    );

    expect(
      screen.getByRole("button", { name: "Person 1" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("navigation", { name: "pagination" }),
    ).toHaveTextContent("1 - 25 of 30");
  });

  it("opens on the tab it's given, with the selected tenant user marked", async () => {
    setup({ initialTab: "tenant-user", selectedUser: TINA_TENANT });

    expect(
      await screen.findByRole("button", { name: "Tina Tenant" }),
    ).toHaveAttribute("aria-current", "true");
    expect(screen.getByRole("tab", { name: "Tenant users" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });

  it("marks and scrolls to the selected person, and picks another with the keyboard", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    const { onSelect } = setup({ selectedUser: SANDY_SALES });

    const selected = await screen.findByRole("button", { name: "Sandy Sales" });
    expect(selected).toHaveAttribute("aria-current", "true");
    expect(scrollIntoView.mock.contexts).toEqual([selected]);

    screen.getByRole("button", { name: "Ian Internal" }).focus();
    await userEvent.keyboard("{Enter}");

    expect(onSelect).toHaveBeenCalledTimes(1);
    expect(onSelect).toHaveBeenCalledWith({
      kind: "user",
      user: IAN_INTERNAL,
    });
  });

  it("scrolls to the selected person again when a search that emptied the list is cleared", async () => {
    const scrollIntoView = jest.fn();
    window.HTMLElement.prototype.scrollIntoView = scrollIntoView;
    setup({ selectedUser: SANDY_SALES });
    await screen.findByRole("button", { name: "Sandy Sales" });

    fetchMock.removeRoutes();
    setupPreviewableUsersEndpoint({ internalUsers: [] });
    const search = screen.getByRole("textbox", { name: "Search for a user" });
    await userEvent.type(search, "Nobody");
    await waitForElementToBeRemoved(() => screen.queryByText("Sandy Sales"));

    fetchMock.removeRoutes();
    setupPreviewableUsersEndpoint({
      internalUsers: [SANDY_SALES, IAN_INTERNAL],
    });
    await userEvent.clear(search);

    const selected = await screen.findByRole("button", { name: "Sandy Sales" });
    expect(scrollIntoView.mock.contexts.at(-1)).toBe(selected);
  });

  it("lists the internal groups that can be previewed, built-in ones first, with member counts, never tenant groups, and searches them by name", async () => {
    setup();

    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));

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
