import userEvent from "@testing-library/user-event";
import { type ReactNode, memo, useState } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { EnterpriseSettings, User } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { MonitorLayout } from "./MonitorLayout";
import { Sidebar } from "./Sidebar";

jest.mock("metabase/common/monitor/analytics", () => ({
  trackMonitorSectionClicked: jest.fn(),
}));

const { trackMonitorSectionClicked } = jest.requireMock(
  "metabase/common/monitor/analytics",
);

interface SetupOpts {
  currentUser?: User;
  settings?: EnterpriseSettings;
  initialRoute?: string;
  isNavbarOpened?: boolean;
  withDataAppsPlugin?: boolean;
  withRemoteSyncPlugin?: boolean;
  children?: ReactNode;
}

function TestSidebarSetter() {
  return (
    <>
      <div data-testid="content">{"Content"}</div>
      <Sidebar containerWidth={1000}>
        <aside data-testid="monitor-sidebar">{"Sidebar"}</aside>
      </Sidebar>
    </>
  );
}

const TestMainContent = memo(function TestMainContent({
  onRender,
}: {
  onRender: () => void;
}) {
  onRender();

  return <div data-testid="content">{"Content"}</div>;
});

function TestSidebarToggle({ onRender }: { onRender: () => void }) {
  const [isOpen, setIsOpen] = useState(false);

  return (
    <>
      <TestMainContent onRender={onRender} />
      <button onClick={() => setIsOpen(true)}>{"Open sidebar"}</button>
      {isOpen && (
        <Sidebar containerWidth={1000}>
          <aside data-testid="monitor-sidebar">{"Sidebar"}</aside>
        </Sidebar>
      )}
    </>
  );
}

const setup = ({
  currentUser = createMockUser({ is_superuser: true }),
  settings = createMockSettings(),
  initialRoute = "/monitor",
  isNavbarOpened = true,
  withDataAppsPlugin = false,
  withRemoteSyncPlugin = false,
  children = <div data-testid="content">{"Content"}</div>,
}: SetupOpts = {}) => {
  const state = createMockState({
    currentUser,
    settings: mockSettings(settings),
  });
  if (withDataAppsPlugin) {
    setupEnterpriseOnlyPlugin("data-apps");
  }
  if (withRemoteSyncPlugin) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }

  setupSettingsEndpoints([]);
  setupPropertiesEndpoints(settings);
  setupUserKeyValueEndpoints({
    namespace: "monitor",
    key: "isNavbarOpened",
    value: isNavbarOpened,
  });

  renderWithProviders(
    <Route element={<MonitorLayout />}>
      <Route path="*" element={children} />
    </Route>,
    {
      initialRoute,
      storeInitialState: state,
      withRouter: true,
    },
  );
};

const CONTENT_MANAGEMENT_GROUP = "Content management";
const LOGS_AND_ACTIVITY_GROUP = "Logs and activity";

describe("MonitorLayout", () => {
  afterEach(() => {
    reinitialize();
  });

  it("groups the sections under static headings with a link for each Monitor section", async () => {
    setup();

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.getByRole("heading", { name: CONTENT_MANAGEMENT_GROUP }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("heading", { name: LOGS_AND_ACTIVITY_GROUP }),
    ).toBeInTheDocument();

    const expectedTabs: [string, string][] = [
      ["Dependency diagnostics", Urls.dependencyDiagnostics()],
      ["Content diagnostics", Urls.contentDiagnostics()],
      ["Erroring questions", Urls.monitorErroringQuestions()],
      ["Alerts management", Urls.monitorNotifications()],
      ["Background tasks", Urls.monitorTasks()],
      ["Scheduled jobs", Urls.monitorJobs()],
      ["Application logs", Urls.monitorLogs()],
      ["Model persistence log", Urls.monitorModelPersistenceLog()],
      ["Session management", Urls.monitorSessions()],
      ["OAuth clients", Urls.monitorOAuthClients()],
      ["API key usage", Urls.monitorApiKeyUsage()],
    ];

    expectedTabs.forEach(([name, href]) => {
      expect(screen.getByRole("link", { name })).toHaveAttribute("href", href);
    });
  });

  const SECTION_CASES = [
    {
      label: "Dependency diagnostics",
      route: Urls.dependencyDiagnostics(),
      section: "diagnostics",
    },
    {
      label: "Content diagnostics",
      route: Urls.contentDiagnostics(),
      section: "content-diagnostics",
    },
    {
      label: "Erroring questions",
      route: Urls.monitorErroringQuestions(),
      section: "erroring-questions",
    },
    {
      label: "Alerts management",
      route: Urls.monitorNotifications(),
      section: "alerts",
    },
    {
      label: "Background tasks",
      route: Urls.monitorTasks(),
      section: "tasks",
    },
    {
      label: "Scheduled jobs",
      route: Urls.monitorJobs(),
      section: "jobs",
    },
    {
      label: "Application logs",
      route: Urls.monitorLogs(),
      section: "logs",
    },
    {
      label: "Model persistence log",
      route: Urls.monitorModelPersistenceLog(),
      section: "model-caching",
    },
    {
      label: "Session management",
      route: Urls.monitorSessions(),
      section: "session-management",
    },
    {
      label: "API key usage",
      route: Urls.monitorApiKeyUsage(),
      section: "api-key-usage",
    },
  ] as const;

  it.each(SECTION_CASES)(
    "marks $label as the current page for its route",
    async ({ label, route }) => {
      setup({ initialRoute: route });

      await waitFor(() => {
        expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
      });

      const activeLink = screen.getByRole("link", { name: label });
      expect(activeLink).toHaveAttribute("aria-current", "page");
      expect(screen.getAllByRole("link", { current: "page" })).toEqual([
        activeLink,
      ]);
    },
  );

  it.each(SECTION_CASES)(
    "tracks opening the $label section",
    async ({ label, section }) => {
      trackMonitorSectionClicked.mockClear();
      setup();

      await userEvent.click(await screen.findByRole("link", { name: label }));

      expect(trackMonitorSectionClicked).toHaveBeenCalledWith(section);
    },
  );

  describe("OAuth clients", () => {
    it("is gated without the session-management feature", async () => {
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            "session-management": false,
          }),
        }),
      });

      const tab = await screen.findByRole("link", { name: "OAuth clients" });
      expect(within(tab).getByTestId("upsell-gem")).toBeInTheDocument();
    });

    it("is ungated once the feature is present", async () => {
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            "session-management": true,
          }),
        }),
      });

      const tab = await screen.findByRole("link", { name: "OAuth clients" });
      expect(within(tab).queryByTestId("upsell-gem")).not.toBeInTheDocument();
    });

    it("tracks opening the section", async () => {
      trackMonitorSectionClicked.mockClear();
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            "session-management": true,
          }),
        }),
      });

      await userEvent.click(
        await screen.findByRole("link", { name: "OAuth clients" }),
      );

      expect(trackMonitorSectionClicked).toHaveBeenCalledWith("oauth-clients");
    });

    it("marks itself the current page on its own route", async () => {
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            "session-management": true,
          }),
        }),
        initialRoute: Urls.monitorOAuthClients(),
      });

      const tab = await screen.findByRole("link", { name: "OAuth clients" });
      expect(tab).toHaveAttribute("aria-current", "page");
      expect(screen.getAllByRole("link", { current: "page" })).toEqual([tab]);
    });
  });

  const AI_AUDITING_SECTION_CASES = [
    {
      label: "Usage stats",
      route: Urls.monitorAiAuditingUsage(),
      section: "ai-auditing-usage-stats",
    },
    {
      label: "Conversations",
      route: Urls.monitorAiAuditingConversations(),
      section: "ai-auditing-conversations",
    },
    {
      label: "MCP analytics",
      route: Urls.monitorAiAuditingMcp(),
      section: "ai-auditing-mcp",
    },
    {
      label: "CLI analytics",
      route: Urls.monitorAiAuditingCli(),
      section: "ai-auditing-cli",
    },
  ] as const;

  it.each([
    ...AI_AUDITING_SECTION_CASES,
    {
      label: "Conversations",
      route: Urls.monitorAiAuditingConversationDetail("convo-0"),
    },
  ])(
    "marks $label as the current page for $route",
    async ({ label, route }) => {
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            audit_app: true,
            ai_controls: true,
          }),
        }),
        initialRoute: route,
      });

      await waitFor(() => {
        expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
      });

      const activeLink = screen.getByRole("link", { name: label });
      expect(activeLink).toHaveAttribute("aria-current", "page");
      expect(screen.getAllByRole("link", { current: "page" })).toEqual([
        activeLink,
      ]);
    },
  );

  it.each(AI_AUDITING_SECTION_CASES)(
    "tracks opening the $label section",
    async ({ label, section }) => {
      trackMonitorSectionClicked.mockClear();
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            audit_app: true,
            ai_controls: true,
          }),
        }),
      });

      await userEvent.click(await screen.findByRole("link", { name: label }));

      expect(trackMonitorSectionClicked).toHaveBeenCalledWith(section);
    },
  );

  it("hides the migrated Tools tabs for an analyst without the monitoring permission", async () => {
    setup({
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: true,
        permissions: { can_access_monitoring: false },
      }),
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.queryByRole("heading", { name: LOGS_AND_ACTIVITY_GROUP }),
    ).not.toBeInTheDocument();

    ["Dependency diagnostics", "Content diagnostics"].forEach((name) => {
      expect(screen.getByRole("link", { name })).toBeInTheDocument();
    });
    [
      "Background tasks",
      "Scheduled jobs",
      "Application logs",
      "Erroring questions",
      "Model persistence log",
      "Alerts management",
    ].forEach((name) => {
      expect(screen.queryByRole("link", { name })).not.toBeInTheDocument();
    });
  });

  it("hides Dependency diagnostics for a monitoring-only user, and hides Alerts management and API key usage (admin-only)", async () => {
    setup({
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: false,
        permissions: { can_access_monitoring: true },
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    [
      "Content diagnostics",
      "Background tasks",
      "Scheduled jobs",
      "Application logs",
      "Model persistence log",
    ].forEach((name) => {
      expect(screen.getByRole("link", { name })).toBeInTheDocument();
    });
    ["Alerts management", "Dependency diagnostics"].forEach((name) => {
      expect(screen.queryByRole("link", { name })).not.toBeInTheDocument();
    });
    // the page loads GET /api/api-key, which is superuser-only
    expect(
      screen.queryByRole("link", { name: "API key usage" }),
    ).not.toBeInTheDocument();
  });

  it("hides Alerts management for an analyst even with the monitoring permission", async () => {
    setup({
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: true,
        permissions: { can_access_monitoring: true },
      }),
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.getByRole("link", { name: "Erroring questions" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Alerts management" }),
    ).not.toBeInTheDocument();
  });

  it("renders the content area", async () => {
    setup();

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(screen.getByTestId("content")).toBeInTheDocument();
  });

  it("shows remote sync branch in header", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({ remote_sync: true }),
        "git-sync-enabled": true,
        "git-sync-branch": "feature-branch",
        "git-sync-type": "read-write",
      }),
      withRemoteSyncPlugin: true,
    });

    const controls = await screen.findByTestId("git-sync-controls");
    expect(within(controls).getByText("feature-branch")).toBeInTheDocument();
  });

  it("renders the AppSwitcher in Monitor view", async () => {
    setup();

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(screen.getByTestId("monitor-main")).toContainElement(
      screen.getByTestId("app-switcher-target"),
    );
  });

  it("renders monitor sidebar outside the padded main content area", async () => {
    setup({ children: <TestSidebarSetter /> });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-sidebar")).toBeInTheDocument();
    });

    expect(screen.getByTestId("monitor-main")).toContainElement(
      screen.getByTestId("content"),
    );
    expect(screen.getByTestId("monitor-main")).not.toContainElement(
      screen.getByTestId("monitor-sidebar"),
    );
    expect(screen.getByTestId("monitor-sidebar-region")).toContainElement(
      screen.getByTestId("monitor-sidebar"),
    );
  });

  it("does not rerender main content when the sidebar is toggled", async () => {
    const onRender = jest.fn();
    setup({ children: <TestSidebarToggle onRender={onRender} /> });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });
    const renderCount = onRender.mock.calls.length;

    await userEvent.click(screen.getByRole("button", { name: "Open sidebar" }));

    expect(screen.getByTestId("monitor-sidebar")).toBeInTheDocument();
    expect(onRender).toHaveBeenCalledTimes(renderCount);
  });

  it.each([
    {
      description: "an analyst",
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: true,
      }),
    },
    {
      description: "a non-admin with the monitoring permission",
      currentUser: createMockUser({
        is_superuser: false,
        permissions: { can_access_monitoring: true },
      }),
    },
  ])(
    "hides Session management (admin-only) for $description",
    async ({ currentUser }) => {
      setup({ currentUser });

      await waitFor(() => {
        expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
      });

      expect(
        screen.queryByRole("link", { name: "Session management" }),
      ).not.toBeInTheDocument();
    },
  );

  const getTabGem = (name: string) =>
    within(screen.getByRole("link", { name })).queryByTestId("upsell-gem");

  it("gates only Erroring questions when audit_app is unavailable", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          dependencies: true,
          content_diagnostics: true,
          audit_app: false,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Erroring questions")).toBeInTheDocument();
    expect(getTabGem("Dependency diagnostics")).not.toBeInTheDocument();
    expect(getTabGem("Content diagnostics")).not.toBeInTheDocument();
  });

  it("gates only Dependency diagnostics when dependencies is unavailable", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          dependencies: false,
          content_diagnostics: true,
          audit_app: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Dependency diagnostics")).toBeInTheDocument();
    expect(getTabGem("Content diagnostics")).not.toBeInTheDocument();
    expect(getTabGem("Erroring questions")).not.toBeInTheDocument();
  });

  it("gates only Content diagnostics when content_diagnostics is unavailable", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          dependencies: true,
          content_diagnostics: false,
          audit_app: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Dependency diagnostics")).not.toBeInTheDocument();
    expect(getTabGem("Content diagnostics")).toBeInTheDocument();
    expect(getTabGem("Erroring questions")).not.toBeInTheDocument();
  });

  it("gates none of the token-feature tabs when all features are available", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          dependencies: true,
          content_diagnostics: true,
          audit_app: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Dependency diagnostics")).not.toBeInTheDocument();
    expect(getTabGem("Content diagnostics")).not.toBeInTheDocument();
    expect(getTabGem("Erroring questions")).not.toBeInTheDocument();
  });

  it.each([
    {
      expectation:
        "gates Session management without the session-management feature",
      hasFeature: false,
      isGated: true,
    },
    {
      expectation:
        "does not gate Session management with the session-management feature",
      hasFeature: true,
      isGated: false,
    },
  ])("$expectation", async ({ hasFeature, isGated }) => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          "session-management": hasFeature,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Session management") !== null).toBe(isGated);
  });

  const AI_AUDITING_GROUP = "AI Auditing";

  it("shows ungated Usage stats, Conversations, and MCP analytics when audit_app and ai_controls are both enabled", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          ai_controls: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.getByRole("heading", { name: AI_AUDITING_GROUP }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Usage stats" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingUsage(),
    );
    expect(getTabGem("Usage stats")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Conversations" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingConversations(),
    );
    expect(screen.getByRole("link", { name: "MCP analytics" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingMcp(),
    );
    expect(screen.getByRole("link", { name: "CLI analytics" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingCli(),
    );
  });

  it.each([
    { label: "Usage stats", icon: "lineandbar" },
    { label: "Conversations", icon: "comment" },
    { label: "MCP analytics", icon: "mcp" },
    { label: "CLI analytics", icon: "code_block" },
  ])("shows the $icon icon for $label", async ({ label, icon }) => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          ai_controls: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      within(screen.getByRole("link", { name: label })).getByRole("img", {
        name: `${icon} icon`,
      }),
    ).toBeInTheDocument();
  });

  it("gates Usage stats and hides Conversations when ai_controls is unavailable", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          ai_controls: false,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(getTabGem("Usage stats")).toBeInTheDocument();
    expect(
      within(screen.getByRole("link", { name: "Usage stats" })).getByRole(
        "img",
        { name: "lineandbar icon" },
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Conversations" }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "CLI analytics" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingCli(),
    );
    expect(getTabGem("CLI analytics")).not.toBeInTheDocument();
  });

  it("hides the whole AI Auditing group when audit_app is unavailable", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: false,
          ai_controls: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.queryByRole("heading", { name: AI_AUDITING_GROUP }),
    ).not.toBeInTheDocument();
    ["Usage stats", "Conversations", "MCP analytics", "CLI analytics"].forEach(
      (name) => {
        expect(screen.queryByRole("link", { name })).not.toBeInTheDocument();
      },
    );
    // The rest of the Monitor nav still renders.
    expect(
      within(screen.getByTestId("monitor-nav")).getByRole("link", {
        name: "Background tasks",
      }),
    ).toHaveAttribute("href", Urls.monitorTasks());
  });

  it("shows Data app analytics in the monitor nav when the token has the data-apps feature", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          "data-apps": true,
        }),
      }),
      withDataAppsPlugin: true,
    });

    const nav = await screen.findByTestId("monitor-nav");
    const link = within(nav).getByRole("link", { name: "Data app analytics" });
    expect(link).toHaveAttribute("href", Urls.monitorAiAuditingDataApps());
    expect(
      within(link).getByRole("img", { name: "app icon" }),
    ).toBeInTheDocument();
  });

  it("hides Data app analytics in the monitor nav when the token lacks the data-apps feature", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          "data-apps": false,
        }),
      }),
      withDataAppsPlugin: true,
    });

    const nav = await screen.findByTestId("monitor-nav");
    // A positive control on the same nav, so the absence isn't a nav that hasn't rendered.
    expect(
      within(nav).getByRole("link", { name: "CLI analytics" }),
    ).toBeInTheDocument();
    expect(
      within(nav).queryByRole("link", { name: "Data app analytics" }),
    ).not.toBeInTheDocument();
  });

  it("hides Data app analytics without data apps plugin, whatever token says", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          "data-apps": true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.getByRole("link", { name: "CLI analytics" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Data app analytics" }),
    ).not.toBeInTheDocument();
  });

  it("marks Data app analytics as the current page on its page", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          "data-apps": true,
        }),
      }),
      initialRoute: Urls.monitorAiAuditingDataApps(),
      withDataAppsPlugin: true,
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    const activeLink = screen.getByRole("link", { name: "Data app analytics" });
    expect(screen.getAllByRole("link", { current: "page" })).toEqual([
      activeLink,
    ]);
  });

  it("tracks opening the Data app analytics section", async () => {
    trackMonitorSectionClicked.mockClear();
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          "data-apps": true,
        }),
      }),
      withDataAppsPlugin: true,
    });

    await userEvent.click(
      await screen.findByRole("link", { name: "Data app analytics" }),
    );

    expect(trackMonitorSectionClicked).toHaveBeenCalledWith(
      "ai-auditing-data-apps",
    );
  });

  it("keeps MCP analytics available when the MCP server toggle is off", async () => {
    setup({
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          ai_controls: true,
        }),
        "mcp-enabled?": false,
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(screen.getByRole("link", { name: "MCP analytics" })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingMcp(),
    );
  });

  it.each([
    ["AI features are disabled", { "ai-features-enabled?": false }],
    ["the AI provider is not configured", { "llm-metabot-configured?": false }],
  ])(
    "keeps Metabot analytics links visible when %s",
    async (_label, settings) => {
      setup({
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            audit_app: true,
            ai_controls: true,
          }),
          ...settings,
        }),
      });

      await waitFor(() => {
        expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
      });

      expect(screen.getByRole("link", { name: "Usage stats" })).toHaveAttribute(
        "href",
        Urls.monitorAiAuditingUsage(),
      );
      expect(
        screen.getByRole("link", { name: "Conversations" }),
      ).toHaveAttribute("href", Urls.monitorAiAuditingConversations());
    },
  );

  it("hides the AI Auditing group for a non-admin user", async () => {
    setup({
      currentUser: createMockUser({
        is_superuser: false,
        is_data_analyst: true,
        permissions: { can_access_monitoring: true },
      }),
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          audit_app: true,
          ai_controls: true,
        }),
      }),
    });

    await waitFor(() => {
      expect(screen.getByTestId("monitor-nav")).toBeInTheDocument();
    });

    expect(
      screen.queryByRole("heading", { name: AI_AUDITING_GROUP }),
    ).not.toBeInTheDocument();
  });
});
