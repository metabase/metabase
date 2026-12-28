import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupBugReportingDetailsEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockAdminAppState,
  createMockAdminState,
} from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { dayjs } from "metabase/dayjs";
import { PaletteModals } from "metabase/palette/components/PaletteModals";
import { Route } from "metabase/router";
import type { Settings, User } from "metabase-types/api";
import {
  createMockCollection,
  createMockMetabaseInfo,
  createMockRemoteSyncWorktree,
  createMockSettings,
  createMockTokenFeatures,
  createMockTokenStatus,
  createMockUser,
} from "metabase-types/api/mocks";

import { AppSwitcher } from "./AppSwitcher";
import type { AppSwitcherApp } from "./types";

const FIRST_NAME = "Testy";
const USER = createMockUser({ first_name: FIRST_NAME });

const REGULAR_ITEMS = [FIRST_NAME, USER.email, "Help", "Sign out"];
const ADMIN_ITEMS = [...REGULAR_ITEMS, "Main app", "Admin"];

const WITH_AREAS = [...ADMIN_ITEMS, "Data studio", "Monitor", "Embedding hub"];

const adminNavItem = {
  getName: () => `People`,
  path: "/admin/people",
  key: "people",
} as const;

type SetupOpts = {
  user?: User;
  settings?: Settings;
};

function TestApp() {
  return (
    <>
      <AppSwitcher />
      <PaletteModals isLoggedIn />
    </>
  );
}

async function setup({
  user = createMockUser(),
  settings = createMockSettings(),
}: SetupOpts = {}) {
  setupBugReportingDetailsEndpoint();
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupDatabasesEndpoints([]);
  setupSearchEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  const settingsState = mockSettings(settings);
  if (settings["token-features"].whitelabel) {
    setupEnterpriseOnlyPlugin("whitelabel");
  }
  const admin = createMockAdminState({
    app: createMockAdminAppState({
      paths: user.is_superuser ? [adminNavItem] : [],
    }),
  });
  const { router, store } = renderWithProviders(
    <Route path="*" element={<TestApp />} />,
    {
      withRouter: true,
      withKBar: true,
      storeInitialState: { admin, settings: settingsState, currentUser: user },
    },
  );
  await openProfileLink();
  return { router, store };
}

describe("AppSwitcher", () => {
  describe("profile", () => {
    it("renders profile and account links", async () => {
      await setup();

      expect(await screen.findByText(FIRST_NAME)).toBeInTheDocument();
      expect(await screen.findByText(USER.email)).toBeInTheDocument();

      expect(
        await screen.findByRole("menuitem", { name: "Help" }),
      ).toBeInTheDocument();

      expect(
        await screen.findByRole("menuitem", { name: "Sign out" }),
      ).toBeInTheDocument();
    });
  });

  describe("self-hosted", () => {
    it("shows standard items to regular users", async () => {
      await setup({ user: createMockUser({ is_superuser: false }) });

      REGULAR_ITEMS.forEach((title) => {
        expect(screen.getByText(title)).toBeInTheDocument();
      });
      expect(screen.queryByText("Admin settings")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("img", { name: /mode/i }),
      ).not.toBeInTheDocument();

      expect(screen.getByTestId("app-switcher-target")).toHaveTextContent("TT");
    });

    it("shows application links to admins", async () => {
      await setup({ user: createMockUser({ is_superuser: true }) });

      ADMIN_ITEMS.forEach((title) => {
        expect(screen.getByText(title)).toBeInTheDocument();
      });

      expect(
        await within(screen.getByTestId("app-switcher-target")).findByRole(
          "img",
          { name: /mode/ },
        ),
      ).toBeInTheDocument();
    });
  });

  describe("active application", () => {
    it("updates the active application as you navigate", async () => {
      const { router } = await setup({
        user: createMockUser({ is_superuser: true }),
      });

      await assertActiveApp("main");

      await userEvent.click(await getAdminMenuItem());
      await openProfileLink();
      await waitFor(() => assertActiveApp("admin"));

      await userEvent.click(await getDataStudioMenuItem());
      await openProfileLink();
      await assertActiveApp("data-studio");

      await userEvent.click(await getMonitorMenuItem());
      await openProfileLink();
      await assertActiveApp("monitor");

      await userEvent.click(await getEmbeddingHubMenuItem());
      await openProfileLink();
      await assertActiveApp("embedding-hub");

      await userEvent.click(await getMainAppMenuItem());
      // "/" is where the landing-page redirect runs
      expect(router?.location.pathname).toBe("/");
      await openProfileLink();
      await assertActiveApp("main");
    });
  });

  describe("hosted", () => {
    it("shows standard items to regular users", async () => {
      await setup({
        user: createMockUser({ is_superuser: false }),
        settings: createMockSettings({ "is-hosted?": true }),
      });

      REGULAR_ITEMS.forEach((title) => {
        expect(screen.getByText(title)).toBeInTheDocument();
      });
      expect(screen.queryByText("Admin settings")).not.toBeInTheDocument();
    });

    it("shows application links to admins", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({ "is-hosted?": true }),
      });

      ADMIN_ITEMS.forEach((title) => {
        expect(screen.getByText(title)).toBeInTheDocument();
      });
    });
  });

  describe("applications", () => {
    it("shows available applications", async () => {
      await setup({ user: createMockUser({ is_superuser: true }) });

      WITH_AREAS.forEach((title) => {
        expect(screen.getByText(title)).toBeInTheDocument();
      });
    });

    it("disables the admin link in a worktree and says why", async () => {
      await setup({
        user: createMockUser({
          is_superuser: true,
          worktree: createMockRemoteSyncWorktree(),
        }),
      });

      const adminItem = screen.getByRole("menuitem", { name: /Admin/ });
      expect(adminItem).toBeDisabled();
      expect(adminItem).not.toHaveAttribute("href");
      await userEvent.hover(adminItem);
      expect(
        await screen.findByText(
          "Admin settings aren't available in a worktree. Leave the worktree first.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Data studio/ }),
      ).toBeEnabled();
    });

    it("hides the embedding hub from non-admins", async () => {
      await setup({ user: createMockUser({ is_superuser: false }) });

      expect(screen.queryByText("Embedding hub")).not.toBeInTheDocument();
    });

    it("renders applications in the designed order", async () => {
      await setup({ user: createMockUser({ is_superuser: true }) });

      const appOrder = [
        "Main app",
        "Admin",
        "Data studio",
        "Monitor",
        "Embedding hub",
      ];
      const menuItems = await screen.findAllByRole("menuitem");
      const appMenuItems = menuItems.filter((menuItem) =>
        appOrder.includes(menuItem.textContent ?? ""),
      );

      expect(appMenuItems.map((menuItem) => menuItem.textContent)).toEqual(
        appOrder,
      );
    });

    it("shows data studio and monitor to entitled analysts", async () => {
      await setup({
        user: createMockUser({ is_data_analyst: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            advanced_permissions: true,
          }),
        }),
      });

      expect(screen.getByText("Data studio")).toBeInTheDocument();
      expect(screen.getByText("Monitor")).toBeInTheDocument();
    });

    // Data Studio and Monitor diagnostics both come with the Data Analyst role rather than a
    // permissions graph, so both pause while the plan lacks the feature.
    it("hides data studio and monitor from analysts without the feature", async () => {
      await setup({
        user: createMockUser({ is_data_analyst: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            advanced_permissions: false,
          }),
        }),
      });

      expect(screen.queryByText("Data studio")).not.toBeInTheDocument();
      expect(screen.queryByText("Monitor")).not.toBeInTheDocument();
    });

    it("shows data studio to admins without advanced permissions", async () => {
      await setup({
        user: createMockUser({ is_superuser: true }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            advanced_permissions: false,
          }),
        }),
      });

      expect(screen.getByText("Data studio")).toBeInTheDocument();
    });
  });

  describe("help submenu", () => {
    describe("'How to use Metabase' link", () => {
      it("shows onboarding for instances older than 30 days", async () => {
        await setup({
          settings: createMockSettings({
            "instance-creation": dayjs().subtract(42, "days").toISOString(),
          }),
        });
        await openHelpSubmenu();

        expect(screen.getByText("How to use Metabase")).toBeInTheDocument();
      });

      it("hides onboarding for new instances", async () => {
        await setup({
          settings: createMockSettings({
            "instance-creation": dayjs().subtract(14, "days").toISOString(),
          }),
        });
        await openHelpSubmenu();

        expect(
          screen.queryByText("How to use Metabase"),
        ).not.toBeInTheDocument();
      });
    });

    describe("help link", () => {
      describe("when the setting is set to hidden", () => {
        it("hides the help link", async () => {
          await setup({
            settings: createMockSettings({ "help-link": "hidden" }),
          });
          await openHelpSubmenu();

          const link = screen.queryByRole("menuitem", { name: /get help/i });

          expect(link).not.toBeInTheDocument();
        });
      });

      describe("when the setting is `custom`", () => {
        it("uses the custom help destination", async () => {
          await setup({
            settings: createMockSettings({
              "help-link": "custom",
              "help-link-custom-destination": "https://custom.example.org/help",
            }),
          });
          await openHelpSubmenu();

          const link = screen.getByRole("menuitem", { name: /get help/i });

          expect(link).toBeInTheDocument();
          expect(link).toHaveProperty(
            "href",
            "https://custom.example.org/help",
          );
        });
      });

      describe("when the setting is `metabase`", () => {
        describe("when admin on paid plan", () => {
          it("loads the diagnostics for the link before the help submenu opens", async () => {
            await setup({
              user: createMockUser({ is_superuser: true }),
              settings: createMockSettings({
                "token-status": createMockTokenStatus({ valid: true }),
                "help-link": "metabase",
              }),
            });

            await waitFor(() =>
              expect(
                fetchMock.callHistory.called("path:/api/bug-reporting/details"),
              ).toBe(true),
            );
            expect(screen.queryByText("Get help")).not.toBeInTheDocument();
          });

          it("uses the premium help destination", async () => {
            await setup({
              user: createMockUser({ is_superuser: true }),
              settings: createMockSettings({
                "token-status": createMockTokenStatus({ valid: true }),
                "help-link": "metabase",
              }),
            });

            await openHelpSubmenu();

            const link = screen.getByRole("menuitem", { name: /get help/i });

            expect(link).toBeInTheDocument();
            const mockBugReportDetails = encodeURIComponent(
              JSON.stringify(createMockMetabaseInfo()),
            );
            const expected = `https://www.metabase.com/help-premium?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=v1&diag=${mockBugReportDetails}`;
            await waitFor(() => expect(link).toHaveProperty("href", expected));

            expect(link).toHaveProperty("href", expected);
          });
        });

        describe("when non admin", () => {
          it("uses the standard help destination", async () => {
            await setup({
              user: createMockUser({ is_superuser: false }),
              settings: createMockSettings({
                "token-status": createMockTokenStatus({ valid: true }),
                "help-link": "metabase",
              }),
            });

            await openHelpSubmenu();

            const link = screen.getByRole("menuitem", { name: /get help/i });

            expect(link).toBeInTheDocument();
            expect(link).toHaveProperty(
              "href",
              "https://www.metabase.com/help?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=v1",
            );
          });
        });
      });
    });

    describe("about", () => {
      it("uses the whitelabel application name for About", async () => {
        await setup({
          settings: createMockSettings({
            "application-name": "New Test Co",
            "application-logo-url": "data:image/png;base64,iVBORw0KGgo=",
            "token-features": createMockTokenFeatures({ whitelabel: true }),
          }),
        });
        await openHelpSubmenu();

        await userEvent.click(
          screen.getByRole("menuitem", { name: "About New Test Co" }),
        );

        expect(
          await screen.findByRole("dialog", {
            name: "Thanks for using New Test Co!",
          }),
        ).toBeInTheDocument();
      });
    });
  });

  describe("help actions", () => {
    it("opens and closes keyboard shortcuts", async () => {
      await setup();
      await openHelpSubmenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: "Keyboard shortcuts" }),
      );

      expect(
        await screen.findByRole("dialog", { name: "Shortcuts" }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });

    it("closes keyboard shortcuts with the global shortcut", async () => {
      await setup();
      await openHelpSubmenu();
      await userEvent.click(
        screen.getByRole("menuitem", { name: "Keyboard shortcuts" }),
      );
      expect(
        await screen.findByRole("dialog", { name: "Shortcuts" }),
      ).toBeInTheDocument();

      await userEvent.keyboard("{Shift>}?{/Shift}");

      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });

    it("keeps diagnostics open when the URL changes", async () => {
      const { router } = await setup();
      await openHelpSubmenu();
      await userEvent.click(
        screen.getByRole("menuitem", { name: "Download diagnostics" }),
      );
      expect(
        await screen.findByRole("dialog", {
          name: "Gather diagnostic information",
        }),
      ).toBeInTheDocument();

      act(() => router?.navigate("/question/1-orders"));

      expect(router?.location.pathname).toBe("/question/1-orders");
      expect(
        screen.getByRole("dialog", { name: "Gather diagnostic information" }),
      ).toBeInTheDocument();
    });

    it("opens and closes diagnostics", async () => {
      await setup();
      await openHelpSubmenu();

      await userEvent.click(
        screen.getByRole("menuitem", { name: "Download diagnostics" }),
      );

      expect(
        await screen.findByRole("dialog", {
          name: "Gather diagnostic information",
        }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });
  });
});

const openProfileLink = async () => {
  await userEvent.click(screen.getByTestId("app-switcher-target"));
  await screen.findByRole("menu");
};

const openHelpSubmenu = async () =>
  await userEvent.click(await screen.findByRole("menuitem", { name: "Help" }));

const assertActiveApp = async (current: AppSwitcherApp["id"]) => {
  expect(
    await within(await getMainAppMenuItem()).findByRole("img", {
      name: current === "main" ? /check_filled/i : /dashboard/i,
    }),
  ).toBeInTheDocument();
  expect(
    await within(await getAdminMenuItem()).findByRole("img", {
      name: current === "admin" ? /check_filled/i : /io/i,
    }),
  ).toBeInTheDocument();
  expect(
    await within(await getDataStudioMenuItem()).findByRole("img", {
      name: current === "data-studio" ? /check_filled/i : /table/i,
    }),
  ).toBeInTheDocument();
  expect(
    await within(await getMonitorMenuItem()).findByRole("img", {
      name: current === "monitor" ? /check_filled/i : /pulse/i,
    }),
  ).toBeInTheDocument();
  expect(
    await within(await getEmbeddingHubMenuItem()).findByRole("img", {
      name: current === "embedding-hub" ? /check_filled/i : /embed/i,
    }),
  ).toBeInTheDocument();
};

const getMainAppMenuItem = () =>
  screen.findByRole("menuitem", { name: /main app/i });
const getAdminMenuItem = () =>
  screen.findByRole("menuitem", { name: /admin/i });
const getDataStudioMenuItem = () =>
  screen.findByRole("menuitem", { name: /data studio/i });
const getMonitorMenuItem = () =>
  screen.findByRole("menuitem", { name: /monitor/i });
const getEmbeddingHubMenuItem = () =>
  screen.findByRole("menuitem", { name: /embedding hub/i });
