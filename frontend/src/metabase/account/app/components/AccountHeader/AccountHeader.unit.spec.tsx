import fetchMock from "fetch-mock";

import {
  LIST_OAUTH_GRANTS_ROUTE,
  setupListOAuthGrantsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import * as Urls from "metabase/urls";
import type { OAuthGrant, User } from "metabase-types/api";
import { createMockOAuthGrant, createMockUser } from "metabase-types/api/mocks";

import { AccountHeader } from "./AccountHeader";

const getUser = (opts?: Partial<User>) =>
  createMockUser({
    id: 1,
    first_name: "John",
    last_name: "Doe",
    email: "john@metabase.test",
    ...opts,
  });

type SetupOpts = {
  user?: User;
  isMfaEnabled?: boolean;
  isMcpEnabled?: boolean;
  grants?: OAuthGrant[];
  path?: string;
};

function setup({
  user = getUser(),
  isMfaEnabled = false,
  isMcpEnabled = true,
  grants = [],
  path,
}: SetupOpts = {}) {
  setupListOAuthGrantsEndpoint(grants);
  const onChangeLocation = jest.fn<void, [string]>();

  renderWithProviders(
    <AccountHeader
      user={user}
      path={path}
      onChangeLocation={onChangeLocation}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "mfa-enforcement": isMfaEnabled ? "optional" : "off",
          "mcp-enabled?": isMcpEnabled,
        }),
      }),
    },
  );

  return { onChangeLocation };
}

describe("AccountHeader", () => {
  it("should show all tabs for a regular user", () => {
    setup();

    expect(screen.getByRole("tab", { name: "Profile" })).toBeInTheDocument();
    expect(
      screen.getByRole("tab", { name: "Authentication" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("tab", { name: "Login History" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("tab", { name: "Connected apps" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("tab", { name: "Notifications" }),
    ).toBeInTheDocument();
  });

  it.each(["ldap", "google"] as const)(
    "login history tab should be available with sso_source %s (metabase#15558)",
    (ssoSource) => {
      setup({ user: getUser({ sso_source: ssoSource }) });

      expect(
        screen.getByRole("tab", { name: "Login History" }),
      ).toBeInTheDocument();
    },
  );

  it("should change location when a tab is selected", () => {
    const { onChangeLocation } = setup();

    fireEvent.click(screen.getByRole("tab", { name: "Profile" }));
    expect(onChangeLocation).toHaveBeenCalledWith("/account/profile");
  });

  describe("authentication tab", () => {
    it("should be selected on the authentication page", () => {
      setup({ path: "/account/authentication" });

      expect(
        screen.getByRole("tab", { name: "Authentication" }),
      ).toHaveAttribute("aria-selected", "true");
    });

    it.each(["active", "inactive"] as const)(
      "should show the tab for an SSO user with an %s Slack account",
      (status) => {
        setup({
          user: getUser({ sso_source: "google", slack_account_status: status }),
        });

        expect(
          screen.getByRole("tab", { name: "Authentication" }),
        ).toBeInTheDocument();
      },
    );

    it("should show the tab for a user who can change their password", () => {
      setup({ user: getUser({ sso_source: null }) });

      expect(
        screen.getByRole("tab", { name: "Authentication" }),
      ).toBeInTheDocument();
    });

    it("should show the tab for a password user when two-factor authentication is disabled for the instance", () => {
      setup({ user: getUser({ sso_source: null }), isMfaEnabled: false });

      expect(
        screen.getByRole("tab", { name: "Authentication" }),
      ).toBeInTheDocument();
    });

    it("should hide the tab for an SSO user who cannot enroll in two-factor authentication", () => {
      setup({ user: getUser({ sso_source: "google" }) });

      expect(
        screen.queryByRole("tab", { name: "Authentication" }),
      ).not.toBeInTheDocument();
    });

    it("should hide the tab for an SSO user even when two-factor authentication is enabled for the instance", () => {
      setup({ user: getUser({ sso_source: "google" }), isMfaEnabled: true });

      expect(
        screen.queryByRole("tab", { name: "Authentication" }),
      ).not.toBeInTheDocument();
    });

    it("should show the tab for an LDAP user when two-factor authentication is enabled for the instance", () => {
      setup({ user: getUser({ sso_source: "ldap" }), isMfaEnabled: true });

      expect(
        screen.getByRole("tab", { name: "Authentication" }),
      ).toBeInTheDocument();
    });

    it.each(["ldap", "google", "jwt", "saml"] as const)(
      "should prevent %s users from editing SSO credentials (metabase#23298)",
      (ssoSource) => {
        setup({
          user: getUser({
            sso_source: ssoSource,
            has_used_password: false,
            slack_account_status: null,
          }),
          isMfaEnabled: false,
        });

        expect(screen.getByText("john@metabase.test")).toBeInTheDocument();
        expect(
          screen.queryByRole("tab", { name: "Authentication" }),
        ).not.toBeInTheDocument();
      },
    );

    it("should hide the tab for an LDAP user when two-factor authentication is disabled for the instance", () => {
      setup({ user: getUser({ sso_source: "ldap" }), isMfaEnabled: false });

      expect(
        screen.queryByRole("tab", { name: "Authentication" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("connected apps tab", () => {
    afterEach(() => {
      delete window.overrideIsWithinIframe;
    });

    it("should hide the tab when MCP is off and no app is connected", async () => {
      setup({ isMcpEnabled: false });

      await waitFor(() => {
        expect(fetchMock.callHistory.called(LIST_OAUTH_GRANTS_ROUTE)).toBe(
          true,
        );
      });
      await act(() => fetchMock.callHistory.flush(true));
      expect(
        screen.queryByRole("tab", { name: "Connected apps" }),
      ).not.toBeInTheDocument();
    });

    it("should show the tab when MCP is off but an app is still connected, so it can be revoked", async () => {
      setup({ isMcpEnabled: false, grants: [createMockOAuthGrant()] });

      expect(
        await screen.findByRole("tab", { name: "Connected apps" }),
      ).toBeInTheDocument();
    });

    it("should hide the tab inside an embedding iframe", () => {
      window.overrideIsWithinIframe = true;
      setup();

      expect(
        screen.queryByRole("tab", { name: "Connected apps" }),
      ).not.toBeInTheDocument();
    });

    it("should show the tab on the connected apps page even when it would be hidden", () => {
      window.overrideIsWithinIframe = true;
      setup({ path: Urls.accountConnectedApps() });

      expect(
        screen.getByRole("tab", { name: "Connected apps" }),
      ).toHaveAttribute("aria-selected", "true");
    });
  });
});
