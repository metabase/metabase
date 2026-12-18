import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupGroupsEndpoint,
  setupPermissionMembershipEndpoint,
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import type { EnterpriseSettings, Tenant, User } from "metabase-types/api";
import {
  createMockGroup,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { PeopleListingApp } from "./PeopleListingApp";

interface SetupOpts {
  external?: boolean;
  showInviteButton?: boolean;
  noResultsMessage?: string;
  users?: User[];
  currentUser?: User;
  tenants?: Tenant[];
  useTenants?: boolean;
  settings?: Partial<EnterpriseSettings>;
}

const setup = ({
  external = false,
  showInviteButton = true,
  noResultsMessage = "No results found",
  users = [createMockUser()],
  currentUser = createMockUser({
    is_superuser: true,
  }),
  tenants = [],
  useTenants = true,
  settings: settingOverrides = {},
}: SetupOpts = {}) => {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({
      tenants: true,
    }),
    "use-tenants": useTenants,
    ...settingOverrides,
  });

  setupEnterprisePlugins();
  setupTenantEntpoints(tenants);

  setupGroupsEndpoint([
    createMockGroup(),
    createMockGroup({
      name: "Admin",
      id: 2,
      magic_group_type: "admin",
    }),
  ]);

  setupUsersEndpoints(users);

  setupPermissionMembershipEndpoint({});

  renderWithProviders(
    <PeopleListingApp
      external={external}
      showInviteButton={showInviteButton}
      noResultsMessage={noResultsMessage}
    >
      <></>
    </PeopleListingApp>,
    {
      storeInitialState: createMockState({
        settings,
        currentUser,
      }),
    },
  );
};

describe("page title", () => {
  it("should show 'People' when tenants is disabled", async () => {
    setup({ useTenants: false });

    expect(
      await screen.findByRole("heading", { name: "People", level: 1 }),
    ).toBeInTheDocument();
  });

  it("should show 'Internal users' when tenants is enabled and viewing internal users", async () => {
    setup({ useTenants: true, external: false });

    expect(
      await screen.findByRole("heading", { name: "Internal users", level: 1 }),
    ).toBeInTheDocument();
  });

  it("should show 'Tenant users' when tenants is enabled and viewing tenant users", async () => {
    setup({ useTenants: true, external: true });

    expect(
      await screen.findByRole("heading", { name: "Tenant users", level: 1 }),
    ).toBeInTheDocument();
  });
});

describe("people table", () => {
  it("should show group association when viewing internal users", async () => {
    setup();

    // The skeleton shows the same headers, so wait for the loaded table
    await waitForLoaderToBeRemoved();
    expect(screen.getByText("Name")).toBeInTheDocument();
    expect(screen.getByText("Email")).toBeInTheDocument();
    expect(screen.getByText("Groups")).toBeInTheDocument();
    expect(screen.getByText("Last Login")).toBeInTheDocument();
  });
});

describe("settings menu", () => {
  it("should offer the user strategy and a force password reset for everyone", async () => {
    setup({ settings: { "email-configured?": true } });

    await userEvent.click(
      await screen.findByRole("button", { name: "People settings" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: "Pick a user strategy" }),
    ).toHaveAttribute("href", "/admin/people/user-strategy");
    expect(
      screen.getByRole("menuitem", { name: "Force password reset" }),
    ).toHaveAttribute("href", "/admin/people/force-reset");
  });

  it("should link the gear straight to the user strategy when email is not set up", async () => {
    setup({ settings: { "email-configured?": false } });

    expect(await screen.findByText("Internal users")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "People settings" }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: /gear/ })).toHaveAttribute(
      "href",
      "/admin/people/user-strategy",
    );
  });

  it("should not replace the menu with a standalone force password reset button", async () => {
    setup();

    expect(await screen.findByText("Invite someone")).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /Force password reset/ }),
    ).not.toBeInTheDocument();
  });

  it("should be hidden when the current user is not an admin", async () => {
    setup({ currentUser: createMockUser({ is_superuser: false }) });

    expect(await screen.findByText("Internal users")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "People settings" }),
    ).not.toBeInTheDocument();
  });

  it("should be hidden on the tenant users page", async () => {
    setup({ external: true });

    expect(await screen.findByText("Tenant users")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "People settings" }),
    ).not.toBeInTheDocument();
  });
});

describe("invite button", () => {
  it("should show when looking at internal users", async () => {
    setup();

    expect(await screen.findByText("Invite someone")).toBeInTheDocument();
  });

  it("should be hidden when the current user is not an admin", () => {
    setup({
      currentUser: createMockUser({
        is_superuser: false,
      }),
    });

    expect(screen.queryByText("Invite someone")).not.toBeInTheDocument();
  });

  it("should hide when showInviteButton is false", () => {
    setup({
      showInviteButton: false,
    });

    expect(screen.queryByText("Invite someone")).not.toBeInTheDocument();
  });
});

describe("no results message", () => {
  it("should show a default message", async () => {
    setup({
      users: [],
    });

    expect(await screen.findByText("No results found")).toBeInTheDocument();
  });

  it("should allow you to show a custom message", async () => {
    const noResultsMessage = "These are not the users you are looking for";
    setup({
      users: [],
      noResultsMessage,
    });

    expect(await screen.findByText(noResultsMessage)).toBeInTheDocument();
  });
});

describe("user menu", () => {
  const ssoUser = createMockUser({
    id: 10,
    email: "sso@example.com",
    sso_source: "saml",
  });

  const openUserMenu = async () => {
    await userEvent.click(
      await screen.findByRole("button", { name: /ellipsis/i }),
    );
    await screen.findByRole("menuitem", { name: "Edit user" });
  };

  it("should offer to reset the password of a password user", async () => {
    setup({ users: [createMockUser({ id: 10, sso_source: null })] });
    await openUserMenu();

    expect(
      screen.getByRole("menuitem", { name: "Reset password" }),
    ).toBeInTheDocument();
  });

  it("should not offer to reset the password of a user whose SSO provider is enabled", async () => {
    setup({ users: [ssoUser], settings: { "saml-enabled": true } });
    await openUserMenu();

    expect(
      screen.queryByRole("menuitem", { name: "Reset password" }),
    ).not.toBeInTheDocument();
  });

  it("should offer to reset password of SSO user who has used password", async () => {
    setup({
      users: [{ ...ssoUser, has_used_password: true }],
      settings: { "saml-enabled": true },
    });
    await openUserMenu();

    expect(
      screen.getByRole("menuitem", { name: "Reset password" }),
    ).toBeInTheDocument();
  });

  it("should offer to reset the password of an SSO user once their provider is disabled", async () => {
    setup({ users: [ssoUser], settings: { "saml-enabled": false } });
    await openUserMenu();

    expect(
      screen.getByRole("menuitem", { name: "Reset password" }),
    ).toBeInTheDocument();
  });
});
