import userEvent from "@testing-library/user-event";

import { setupBugReportingDetailsEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { PLUGIN_SECURITY_CENTER, reinitialize } from "metabase/plugins";
import type { AdminPath } from "metabase/redux/store";
import { Route } from "metabase/router";
import {
  createMockSettings,
  createMockTokenStatus,
  createMockUser,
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
  isAdmin?: boolean;
  hasMonitoringPermission?: boolean;
  isPaidPlan?: boolean;
  adminPaths?: AdminPath[];
};

const setup = ({
  isAdmin = false,
  hasMonitoringPermission = false,
  isPaidPlan = false,
  adminPaths = [],
}: SetupOpts) => {
  setupBugReportingDetailsEndpoint();
  const state = createMockState({
    currentUser: createMockUser({
      is_superuser: isAdmin,
      permissions: { can_access_monitoring: hasMonitoringPermission },
    }),
    settings: mockSettings(
      createMockSettings({
        "token-status": createMockTokenStatus({ valid: isPaidPlan }),
      }),
    ),
  });

  return renderWithProviders(
    <Route
      path="*"
      element={<AdminNavbar path="/admin" adminPaths={adminPaths} />}
    />,
    {
      storeInitialState: state,
      withRouter: true,
      initialRoute: "/admin",
      withKBar: true,
    },
  );
};

const setupTabs = async ({
  adminPaths = ADMIN_PATHS,
}: Pick<SetupOpts, "adminPaths"> = {}) => {
  const { router } = setup({ isAdmin: true, adminPaths });

  // The digit shortcut is registered from an effect; a keystroke dispatched in
  // the same tick as the initial render lands before that and is lost.
  await screen.findByTestId("admin-navbar");

  return { router };
};

describe("AdminNavbar", () => {
  describe("StoreLink visibility", () => {
    it("does not show store link when user is not an admin", () => {
      setup({ isAdmin: false, isPaidPlan: true });
      expect(screen.queryByTestId("store-link")).not.toBeInTheDocument();
    });

    it("shows store link when user is admin and not on paid plan", () => {
      setup({ isAdmin: true, isPaidPlan: false });
      expect(screen.getByTestId("store-link")).toBeInTheDocument();
    });

    it("does not show store link when user is admin and on paid plan", () => {
      setup({ isAdmin: true, isPaidPlan: true });
      expect(screen.queryByTestId("store-link")).not.toBeInTheDocument();
    });
  });

  describe("Security Center tab", () => {
    function SecurityNavItemStub() {
      return <li>Security</li>;
    }

    beforeEach(() => {
      PLUGIN_SECURITY_CENTER.isEnabled = true;
      PLUGIN_SECURITY_CENTER.SecurityCenterNavItem = SecurityNavItemStub;
      PLUGIN_SECURITY_CENTER.SecurityCenterMobileNavItem = SecurityNavItemStub;
    });

    afterEach(() => {
      reinitialize();
    });

    it("hides the Security tab for non-admins without the monitoring permission", () => {
      setup({ isAdmin: false });
      expect(screen.queryByText("Security")).not.toBeInTheDocument();
    });

    it("shows the Security tab for non-admins with the monitoring permission", () => {
      setup({ isAdmin: false, hasMonitoringPermission: true });
      expect(screen.getByText("Security")).toBeInTheDocument();
    });

    it("shows the Security item in the mobile menu for non-admins with the monitoring permission", async () => {
      setup({ isAdmin: false, hasMonitoringPermission: true });

      await userEvent.click(screen.getByLabelText("Toggle navigation"));

      expect(
        within(
          screen.getByRole("list", { name: "Navigation links" }),
        ).getByText("Security"),
      ).toBeInTheDocument();
    });

    it("hides the Security item in the mobile menu for non-admins without the monitoring permission", async () => {
      setup({ isAdmin: false });

      await userEvent.click(screen.getByLabelText("Toggle navigation"));

      expect(
        within(
          screen.getByRole("list", { name: "Navigation links" }),
        ).queryByText("Security"),
      ).not.toBeInTheDocument();
    });

    it("shows the Security tab for admins when the plugin is enabled", () => {
      setup({ isAdmin: true });
      expect(screen.getByText("Security")).toBeInTheDocument();
    });

    it("hides the Security tab for admins when the plugin is disabled", () => {
      PLUGIN_SECURITY_CENTER.isEnabled = false;
      setup({ isAdmin: true });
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
