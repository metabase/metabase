import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupBugReportingDetailsEndpoint,
  setupHealthChecksEndpoint,
  setupSecurityAdvisoriesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { AdminPath } from "metabase/redux/store";
import { Route } from "metabase/router";
import type { Settings, User } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockTokenStatus,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { AdminNavbar } from "./AdminNavbar";

// The real tab list and its order live with `getAdminPaths`, which pins them in
// its own spec. Here the list is a fixture: what matters is that digit N routes
// to the Nth tab, whatever the tabs happen to be.
const ADMIN_PATHS: AdminPath[] = [
  { key: "settings", path: "/admin/settings", getName: () => "Settings" },
  { key: "databases", path: "/admin/databases", getName: () => "Databases" },
  { key: "people", path: "/admin/people", getName: () => "People" },
];

type SetupOpts = {
  user?: User;
  settings?: Settings;
  adminPaths?: AdminPath[];
};

function setup({
  user = createMockUser(),
  settings = createMockSettings({
    "token-features": createMockTokenFeatures({ admin_security_center: true }),
  }),
  adminPaths = [],
}: SetupOpts = {}) {
  reinitialize();
  setupBugReportingDetailsEndpoint();
  setupHealthChecksEndpoint([]);
  setupSecurityAdvisoriesEndpoint([]);
  const settingsState = mockSettings(settings);
  if (settings["token-features"].admin_security_center) {
    setupEnterprisePlugins();
  }
  return renderWithProviders(
    <Route
      path="*"
      element={<AdminNavbar path="/admin" adminPaths={adminPaths} />}
    />,
    {
      storeInitialState: createMockState({
        currentUser: user,
        settings: settingsState,
      }),
      withRouter: true,
      initialRoute: "/admin",
      withKBar: true,
    },
  );
}

const setupTabs = async ({
  adminPaths = ADMIN_PATHS,
}: Pick<SetupOpts, "adminPaths"> = {}) => {
  const { router } = setup({
    user: createMockUser({ is_superuser: true }),
    adminPaths,
  });

  // The digit shortcut is registered from an effect; a keystroke dispatched in
  // the same tick as the initial render lands before that and is lost.
  await screen.findByTestId("admin-navbar");

  return { router };
};

describe("AdminNavbar", () => {
  describe("StoreLink visibility", () => {
    it("does not show store link when user is not an admin", () => {
      setup({
        user: createMockUser({ is_superuser: false }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            admin_security_center: true,
          }),
          "token-status": createMockTokenStatus({ valid: true }),
        }),
      });
      expect(screen.queryByTestId("store-link")).not.toBeInTheDocument();
    });

    it("shows store link when user is admin and not on paid plan", () => {
      setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            admin_security_center: true,
          }),
          "token-status": createMockTokenStatus({ valid: false }),
        }),
      });
      expect(screen.getByTestId("store-link")).toBeInTheDocument();
    });

    it("links the store icon to the store upgrade entry point", () => {
      setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            admin_security_center: true,
          }),
          "token-status": createMockTokenStatus({ valid: false }),
        }),
      });

      const url = new URL(
        screen.getByTestId("store-link").getAttribute("href") ?? "",
      );
      expect(url.pathname).toBe("/upgrade");
      expect(url.search).toMatch(/^\?utm_source=product&utm_medium=upsell/);
    });

    it("does not show store link when user is admin and on paid plan", () => {
      setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            admin_security_center: true,
          }),
          "token-status": createMockTokenStatus({ valid: true }),
        }),
      });
      expect(screen.queryByTestId("store-link")).not.toBeInTheDocument();
    });
  });

  describe("Security Center tab", () => {
    it("hides the Security tab for non-admins without the monitoring permission", () => {
      setup({ user: createMockUser({ is_superuser: false }) });
      expect(screen.queryByText("Security")).not.toBeInTheDocument();
    });

    it("shows the Security tab for non-admins with the monitoring permission", () => {
      setup({
        user: createMockUser({
          is_superuser: false,
          permissions: createMockUserPermissions({
            can_access_monitoring: true,
          }),
        }),
      });
      expect(screen.getByText("Security")).toBeInTheDocument();
    });

    it("shows the Security item in the mobile menu for non-admins with the monitoring permission", async () => {
      setup({
        user: createMockUser({
          is_superuser: false,
          permissions: createMockUserPermissions({
            can_access_monitoring: true,
          }),
        }),
      });

      await userEvent.click(screen.getByLabelText("Toggle navigation"));

      expect(
        within(
          screen.getByRole("list", { name: "Navigation links" }),
        ).getByText("Security"),
      ).toBeInTheDocument();
    });

    it("hides the Security item in the mobile menu for non-admins without the monitoring permission", async () => {
      setup({ user: createMockUser({ is_superuser: false }) });

      await userEvent.click(screen.getByLabelText("Toggle navigation"));

      expect(
        within(
          screen.getByRole("list", { name: "Navigation links" }),
        ).queryByText("Security"),
      ).not.toBeInTheDocument();
    });

    it("shows the Security tab for admins when the plugin is enabled", () => {
      setup({ user: createMockUser({ is_superuser: true }) });
      expect(screen.getByText("Security")).toBeInTheDocument();
    });

    it("hides the Security tab for admins when the plugin is disabled", () => {
      setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            admin_security_center: false,
          }),
        }),
      });
      expect(screen.queryByText("Security")).not.toBeInTheDocument();
    });
  });

  describe("mobile navigation", () => {
    it("toggles the navigation links", async () => {
      setup({ adminPaths: ADMIN_PATHS });
      const toggle = screen.getByRole("button", { name: "Toggle navigation" });
      expect(
        screen.queryByRole("list", { name: "Navigation links" }),
      ).not.toBeInTheDocument();
      await userEvent.click(toggle);
      const links = screen.getByRole("list", { name: "Navigation links" });
      expect(
        within(links).getByRole("link", { name: "Settings" }),
      ).toHaveAttribute("href", "/admin/settings");
      await userEvent.click(toggle);
      expect(
        screen.queryByRole("list", { name: "Navigation links" }),
      ).not.toBeInTheDocument();
    });

    it("closes the links when clicking outside", async () => {
      setup({ adminPaths: ADMIN_PATHS });
      await userEvent.click(
        screen.getByRole("button", { name: "Toggle navigation" }),
      );
      expect(
        screen.getByRole("list", { name: "Navigation links" }),
      ).toBeInTheDocument();
      await userEvent.click(document.body);
      expect(
        screen.queryByRole("list", { name: "Navigation links" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("tab shortcuts", () => {
    it.each(
      ADMIN_PATHS.map(
        (adminPath, index) =>
          [`${index + 1}`, adminPath.key, adminPath.path] as const,
      ),
    )("pressing %s goes to the %s tab", async (key, _key, pathname) => {
      const { router } = await setupTabs();

      await userEvent.keyboard(key);

      await waitFor(() => expect(router?.location.pathname).toBe(pathname));
    });

    it("ignores digits past the end of the tab list", async () => {
      const { router } = await setupTabs();

      await userEvent.keyboard(`${ADMIN_PATHS.length + 1}`);
      expect(router?.location.pathname).toBe("/admin");

      // The handler is live — the out-of-range digit was ignored, not dropped.
      await userEvent.keyboard("2");
      await waitFor(() =>
        expect(router?.location.pathname).toBe(ADMIN_PATHS[1].path),
      );
    });
  });
});
