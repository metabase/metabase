import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { lazyLoaders } from "__support__/lazy-routes";
import {
  setupContentDiagnosticsCountsEndpoint,
  setupDependencyCountsEndpoint,
  setupListSessionsEndpoint,
  setupSessionCountsEndpoint,
  setupTaskCountsEndpoint,
} from "__support__/server-mocks";
import { createMockSettingsState, createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { PLUGIN_AUDIT, PLUGIN_DATA_APPS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TokenFeatures } from "metabase-types/api";
import {
  createMockSession,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { getMonitorRedirects, getMonitorRoutes } from "./routes";

type MonitorGuard =
  | "CanAccessMonitor"
  | "CanAccessDependencyDiagnostics"
  | "CanAccessContentDiagnostics"
  | "CanAccessMonitoringTools"
  | "CanAccessAlertsManagement"
  | "CanAccessSessionManagement"
  | "CanAccessAiAuditing";

/**
 * These specs assert route-tree structure, not access policy, so the guards are
 * stubbed to allow by default. Adding a guard here makes it deny instead, which
 * is how a single section gets blocked without touching permissions state.
 */
const mockDeniedGuards = new Set<MonitorGuard>();

jest.mock("./route-guards", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  const stubGuard = (name: MonitorGuard) => {
    const Guard = () =>
      mockDeniedGuards.has(name) ? (
        <div data-testid="unauthorized-marker">{"Unauthorized"}</div>
      ) : (
        <Outlet />
      );
    return Guard;
  };

  return {
    CanAccessMonitor: stubGuard("CanAccessMonitor"),
    CanAccessDependencyDiagnostics: stubGuard("CanAccessDependencyDiagnostics"),
    CanAccessContentDiagnostics: stubGuard("CanAccessContentDiagnostics"),
    CanAccessMonitoringTools: stubGuard("CanAccessMonitoringTools"),
    CanAccessAlertsManagement: stubGuard("CanAccessAlertsManagement"),
    CanAccessSessionManagement: stubGuard("CanAccessSessionManagement"),
    CanAccessAiAuditing: stubGuard("CanAccessAiAuditing"),
  };
});

jest.mock("metabase-enterprise/settings", () => ({
  hasPremiumFeature: jest.fn().mockReturnValue(true),
}));

const { hasPremiumFeature } = jest.requireMock<{
  hasPremiumFeature: jest.Mock<boolean, [string]>;
}>("metabase-enterprise/settings");

jest.mock(
  "metabase-enterprise/monitor/ai-auditing/mcp-analytics/components/McpAnalyticsSectionLayout",
  () => {
    const { Outlet } = jest.requireActual("metabase/router");
    return {
      McpAnalyticsSectionLayout: () => (
        <div>
          <h1>{"MCP analytics"}</h1>
          <Outlet />
        </div>
      ),
    };
  },
);
jest.mock(
  "metabase-enterprise/monitor/ai-auditing/mcp-analytics/components/McpUsagePage",
  () => ({ McpUsagePage: () => <div>{"MCP usage page"}</div> }),
);

jest.mock("./components/MonitorLayout", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  const { MonitorMain } = jest.requireActual(
    "./components/MonitorLayout/MonitorMain",
  );
  return { MonitorLayout: () => <Outlet />, MonitorMain };
});
jest.mock(
  "metabase/monitor/dependency-diagnostics/DependencyDiagnosticsSectionLayout",
  () => {
    const { Outlet } = jest.requireActual("metabase/router");
    return {
      DependencyDiagnosticsSectionLayout: () => (
        <div data-testid="diagnostics-section">
          <Outlet />
        </div>
      ),
    };
  },
);
jest.mock(
  "metabase/monitor/content-diagnostics/ContentDiagnosticsSectionLayout",
  () => {
    const { Outlet } = jest.requireActual("metabase/router");
    return {
      ContentDiagnosticsSectionLayout: () => (
        <div data-testid="content-diagnostics-section">
          <Outlet />
        </div>
      ),
    };
  },
);

jest.mock("metabase-enterprise/monitor/dependency-diagnostics/pages", () => ({
  BrokenDependencyDiagnosticsPage: () => <div>{"Broken page"}</div>,
  UnreferencedDependencyDiagnosticsPage: () => <div>{"Unreferenced page"}</div>,
}));
jest.mock("metabase-enterprise/monitor/content-diagnostics/pages", () => ({
  StaleContentPage: () => <div>{"Stale content page"}</div>,
}));
jest.mock(
  "metabase-enterprise/monitor/oauth-client-management/OAuthClientsPage",
  () => ({
    OAuthClientsPage: () => (
      <div data-testid="oauth-clients-page">{"OAuth clients"}</div>
    ),
  }),
);

jest.mock("metabase/monitor/tools/components/Logs", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  return {
    Logs: () => (
      <div data-testid="logs-page">
        {"Logs"}
        <Outlet />
      </div>
    ),
  };
});
jest.mock("metabase/monitor/tools/components/JobInfoApp", () => ({
  JobInfoApp: () => <div data-testid="jobs-page">{"Jobs"}</div>,
}));
jest.mock(
  "metabase/monitor/tools/components/ModelPersistenceLogJobs/ModelPersistenceLogJobs",
  () => ({
    ModelPersistenceLogPage: () => (
      <div data-testid="model-persistence-log-page">
        {"Model persistence log"}
      </div>
    ),
  }),
);
jest.mock(
  "metabase/monitor/tools/components/ModelPersistenceLogJobs/ModelPersistenceLogJobModal",
  () => ({ ModelPersistenceLogJobModal: () => null }),
);
jest.mock("metabase/monitor/tools/components/LogLevelsModal", () => ({
  LogLevelsModal: () => null,
}));
jest.mock("metabase/monitor/tools/components/MonitorUpsell", () => ({
  MonitorUpsell: () => (
    <div data-testid="errors-upsell">{"Erroring questions"}</div>
  ),
}));

jest.mock("metabase/monitor/tools/components/TaskListPage", () => ({
  TaskListPage: () => <div data-testid="task-list-page">{"Task list"}</div>,
}));
jest.mock("metabase/monitor/tools/components/TaskDetailsPage", () => ({
  TaskDetailsPage: () => (
    <div data-testid="task-details-page">{"Task details"}</div>
  ),
}));
jest.mock("metabase/monitor/tools/components/TaskRunsPage", () => ({
  TaskRunsPage: () => <div data-testid="task-runs-page">{"Task runs"}</div>,
}));
jest.mock("metabase/monitor/tools/components/TaskRunDetailsPage", () => ({
  TaskRunDetailsPage: () => (
    <div data-testid="task-run-details-page">{"Task run details"}</div>
  ),
}));
jest.mock(
  "metabase/monitor/tools/notifications/NotificationsAdminPage",
  () => ({
    NotificationsAdminPage: () => (
      <div data-testid="notifications-page">{"Notifications"}</div>
    ),
  }),
);

const UPSELL_TITLE =
  "Find and fix broken dependencies without hunting them down";
const CONTENT_DIAGNOSTICS_UPSELL_TITLE =
  "Find and clean up stale content without hunting it down";
const SESSION_MANAGEMENT_UPSELL_DESCRIPTION =
  /See who is signed in to your Metabase. Revoke individual sessions/;
const OAUTH_CLIENTS_UPSELL_TITLE =
  "See which programs can act as your users, and cut one off";

type SetupOpts = {
  initialRoute: string;
  user?: ReturnType<typeof createMockUser>;
  /** Guards to make deny access, so a section can be blocked in isolation. */
  deny?: MonitorGuard[];
  tokenFeatures?: Partial<TokenFeatures>;
};

const setup = ({
  initialRoute,
  user = createMockUser({ is_superuser: true }),
  deny = [],
  tokenFeatures,
}: SetupOpts) => {
  setupContentDiagnosticsCountsEndpoint();
  setupDependencyCountsEndpoint();
  setupTaskCountsEndpoint();
  deny.forEach((guard) => mockDeniedGuards.add(guard));

  return renderWithProviders(
    <Route path="/">
      {getMonitorRedirects()}
      {getMonitorRoutes()}
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: createMockState({
        currentUser: user,
        settings: createMockSettingsState({
          "token-features": createMockTokenFeatures(tokenFeatures),
        }),
      }),
    },
  );
};

const enableAiAuditingRoutes = () => {
  PLUGIN_AUDIT.isAiAuditingEnabled = true;
  PLUGIN_AUDIT.getAiAuditingRoutes = () => (
    <Route
      path="usage"
      element={<div data-testid="ai-auditing-page">AI Auditing</div>}
    />
  );
};

describe("monitor routes", () => {
  afterEach(() => {
    reinitialize();
    mockDeniedGuards.clear();
    hasPremiumFeature.mockReturnValue(true);
  });

  // Route factories name their page in an `import()`, so nothing type-checks the
  // path or the export. Resolving every lazy loader is the cheap guard against a
  // typo that would otherwise surface as a blank page. Runs against default (OSS)
  // plugin state, so both diagnostics sections are on their upsell branch.
  it("resolves every lazy page", async () => {
    const loaders = lazyLoaders(getMonitorRoutes());

    expect(loaders).toHaveLength(21);

    for (const load of loaders) {
      expect((await load()).Component).toBeDefined();
    }
  });

  describe("getMonitorRoutes", () => {
    describe("OSS (Dependency Diagnostics disabled)", () => {
      it("renders the upsell at /monitor/dependency-diagnostics", async () => {
        setup({ initialRoute: "/monitor/dependency-diagnostics" });

        expect(await screen.findByText(UPSELL_TITLE)).toBeInTheDocument();
        expect(
          screen.queryByTestId("diagnostics-section"),
        ).not.toBeInTheDocument();
      });

      it("renders the upsell for child paths (e.g. /broken)", async () => {
        setup({ initialRoute: "/monitor/dependency-diagnostics/broken" });

        expect(await screen.findByText(UPSELL_TITLE)).toBeInTheDocument();
        expect(screen.queryByText("Broken page")).not.toBeInTheDocument();
      });
    });

    describe("OSS (Content Diagnostics disabled)", () => {
      it("renders the upsell for content diagnostics child paths", async () => {
        setup({ initialRoute: "/monitor/content-diagnostics/stale" });

        expect(
          await screen.findByText(CONTENT_DIAGNOSTICS_UPSELL_TITLE),
        ).toBeInTheDocument();
        expect(
          screen.queryByTestId("content-diagnostics-section"),
        ).not.toBeInTheDocument();
        expect(
          screen.queryByText("Stale content page"),
        ).not.toBeInTheDocument();
      });
    });

    describe("EE (Dependency Diagnostics enabled)", () => {
      it("renders the diagnostics section and child routes instead of the upsell", async () => {
        setupEnterpriseOnlyPlugin("monitor_dependency_diagnostics");

        setup({ initialRoute: "/monitor/dependency-diagnostics/broken" });

        expect(
          await screen.findByTestId("diagnostics-section"),
        ).toBeInTheDocument();
        expect(screen.getByText("Broken page")).toBeInTheDocument();
        expect(screen.queryByText(UPSELL_TITLE)).not.toBeInTheDocument();
      });

      it("redirects the diagnostics index to the broken route", async () => {
        setupEnterpriseOnlyPlugin("monitor_dependency_diagnostics");

        setup({ initialRoute: "/monitor/dependency-diagnostics" });

        expect(await screen.findByText("Broken page")).toBeInTheDocument();
      });
    });

    describe("EE (Content Diagnostics enabled)", () => {
      it("renders the content diagnostics section and child routes instead of the upsell", async () => {
        setupEnterpriseOnlyPlugin("monitor_content_diagnostics");

        setup({ initialRoute: "/monitor/content-diagnostics/stale" });

        expect(
          await screen.findByTestId("content-diagnostics-section"),
        ).toBeInTheDocument();
        expect(screen.getByText("Stale content page")).toBeInTheDocument();
        expect(
          screen.queryByText(CONTENT_DIAGNOSTICS_UPSELL_TITLE),
        ).not.toBeInTheDocument();
      });

      it("redirects the content diagnostics index to the stale route", async () => {
        setupEnterpriseOnlyPlugin("monitor_content_diagnostics");

        setup({ initialRoute: "/monitor/content-diagnostics" });

        expect(
          await screen.findByText("Stale content page"),
        ).toBeInTheDocument();
      });
    });

    describe("Session management", () => {
      /** Initializes the session management plugin with or without its token feature */
      const setupSessionManagement = ({
        hasFeature,
      }: {
        hasFeature: boolean;
      }) => {
        hasPremiumFeature.mockImplementation(
          (feature) => hasFeature || feature !== "session-management",
        );
        setupEnterpriseOnlyPlugin("monitor_session_management");
        mockGetBoundingClientRect({ height: 800, width: 1000 });
        setupSessionCountsEndpoint({ active: 1, ended: 0 });
        setupListSessionsEndpoint([createMockSession({ id: "a-session" })]);
      };

      it("shows the upsell to an admin whose token lacks the feature", async () => {
        setupSessionManagement({ hasFeature: false });

        setup({ initialRoute: Urls.monitorSessions() });

        expect(
          await screen.findByText(SESSION_MANAGEMENT_UPSELL_DESCRIPTION),
        ).toBeInTheDocument();
        expect(screen.queryByTestId("sessions-table")).not.toBeInTheDocument();
      });

      it("shows the sessions instead of the upsell with the feature", async () => {
        setupSessionManagement({ hasFeature: true });

        setup({ initialRoute: Urls.monitorSessions() });

        expect(
          await screen.findByTestId("session-row-a-session"),
        ).toBeInTheDocument();
        expect(screen.getByTestId("sessions-table")).toBeInTheDocument();
        expect(
          screen.queryByText(SESSION_MANAGEMENT_UPSELL_DESCRIPTION),
        ).not.toBeInTheDocument();
      });

      it.each([{ hasFeature: true }, { hasFeature: false }])(
        "blocks the sessions route when its guard denies (feature: $hasFeature)",
        async ({ hasFeature }) => {
          setupSessionManagement({ hasFeature });

          setup({
            initialRoute: Urls.monitorSessions(),
            deny: ["CanAccessSessionManagement"],
          });

          expect(
            await screen.findByTestId("unauthorized-marker"),
          ).toBeInTheDocument();
          expect(
            screen.queryByText(SESSION_MANAGEMENT_UPSELL_DESCRIPTION),
          ).not.toBeInTheDocument();
          expect(
            screen.queryByTestId("sessions-table"),
          ).not.toBeInTheDocument();
        },
      );
    });

    describe("OAuth clients", () => {
      /** Initializes the OAuth client management plugin with or without its token feature */
      const setupOAuthClientManagement = ({
        hasFeature,
      }: {
        hasFeature: boolean;
      }) => {
        hasPremiumFeature.mockImplementation(
          (feature) => hasFeature || feature !== "session-management",
        );
        setupEnterpriseOnlyPlugin("monitor_oauth_client_management");
      };

      it("shows the upsell to an admin whose token lacks the session-management feature", async () => {
        setupOAuthClientManagement({ hasFeature: false });

        setup({ initialRoute: Urls.monitorOAuthClients() });

        expect(
          await screen.findByText(OAUTH_CLIENTS_UPSELL_TITLE),
        ).toBeInTheDocument();
        expect(
          screen.queryByTestId("oauth-clients-page"),
        ).not.toBeInTheDocument();
      });

      it.each([
        Urls.monitorOAuthClients(),
        `${Urls.monitorOAuthClients()}/some-id`,
      ])(
        "renders the page at %s with the session-management feature",
        async (initialRoute) => {
          setupOAuthClientManagement({ hasFeature: true });

          setup({ initialRoute });

          expect(
            await screen.findByTestId("oauth-clients-page"),
          ).toBeInTheDocument();
          expect(
            screen.queryByText(OAUTH_CLIENTS_UPSELL_TITLE),
          ).not.toBeInTheDocument();
        },
      );

      it.each([{ hasFeature: true }, { hasFeature: false }])(
        "blocks the OAuth clients route when its guard denies (feature: $hasFeature)",
        async ({ hasFeature }) => {
          setupOAuthClientManagement({ hasFeature });

          setup({
            initialRoute: Urls.monitorOAuthClients(),
            deny: ["CanAccessSessionManagement"],
          });

          expect(
            await screen.findByTestId("unauthorized-marker"),
          ).toBeInTheDocument();
          expect(
            screen.queryByTestId("oauth-clients-page"),
          ).not.toBeInTheDocument();
          expect(
            screen.queryByText(OAUTH_CLIENTS_UPSELL_TITLE),
          ).not.toBeInTheDocument();
        },
      );
    });

    describe("index redirect (/monitor)", () => {
      it("sends analysts to dependency diagnostics", async () => {
        const { router } = setup({
          initialRoute: "/monitor",
          user: createMockUser({
            is_superuser: false,
            is_data_analyst: true,
          }),
          tokenFeatures: { advanced_permissions: true },
        });

        await waitFor(() =>
          expect(router?.location.pathname).toBe(
            "/monitor/dependency-diagnostics",
          ),
        );
      });

      it("sends monitoring-only users to background tasks", async () => {
        const { router } = setup({
          initialRoute: "/monitor",
          user: createMockUser({
            is_superuser: false,
            is_data_analyst: false,
            permissions: { can_access_monitoring: true },
          }),
        });

        await waitFor(() =>
          expect(router?.location.pathname).toBe(Urls.monitorTasksList()),
        );
      });
    });

    describe("unknown routes", () => {
      it("renders the NotFound page inside the Monitor layout", async () => {
        setup({ initialRoute: "/monitor/does-not-exist" });

        expect(await screen.findByLabelText("error page")).toBeInTheDocument();
      });

      it("blocks section routes when the section guard denies", async () => {
        setup({
          initialRoute: "/monitor/logs",
          deny: ["CanAccessMonitoringTools"],
        });

        expect(
          await screen.findByTestId("unauthorized-marker"),
        ).toBeInTheDocument();
        expect(screen.queryByTestId("logs-page")).not.toBeInTheDocument();
      });

      it("blocks the notifications route when its own guard denies, independent of the Tools guard", async () => {
        setup({
          initialRoute: "/monitor/notifications",
          deny: ["CanAccessAlertsManagement"],
        });

        expect(
          await screen.findByTestId("unauthorized-marker"),
        ).toBeInTheDocument();
        expect(
          screen.queryByTestId("notifications-page"),
        ).not.toBeInTheDocument();
      });

      it("blocks the AI Auditing route when its own guard denies", async () => {
        enableAiAuditingRoutes();

        setup({
          initialRoute: Urls.monitorAiAuditingUsage(),
          deny: ["CanAccessAiAuditing"],
        });

        expect(
          await screen.findByTestId("unauthorized-marker"),
        ).toBeInTheDocument();
        expect(
          screen.queryByTestId("ai-auditing-page"),
        ).not.toBeInTheDocument();
      });

      it("blocks Data app analytics when the AI Auditing guard denies", async () => {
        // The real AI Auditing routes, so it's their data-apps route the guard has to block.
        setupEnterpriseOnlyPlugin("audit_app");
        PLUGIN_DATA_APPS.isEnabled = true;

        setup({
          initialRoute: Urls.monitorAiAuditingDataApps(),
          deny: ["CanAccessAiAuditing"],
        });

        expect(
          await screen.findByTestId("unauthorized-marker"),
        ).toBeInTheDocument();
        expect(screen.queryByLabelText("error page")).not.toBeInTheDocument();
      });

      it("renders NotFound for unknown paths even when every section guard denies (catch-all sits outside the guards)", async () => {
        setup({
          initialRoute: "/monitor/does-not-exist",
          deny: [
            "CanAccessDependencyDiagnostics",
            "CanAccessContentDiagnostics",
            "CanAccessMonitoringTools",
          ],
        });

        expect(await screen.findByLabelText("error page")).toBeInTheDocument();
        expect(
          screen.queryByTestId("unauthorized-marker"),
        ).not.toBeInTheDocument();
      });
    });
  });

  describe("AI Auditing token gate", () => {
    // The real audit_app plugin, initialized against the given audit_app feature, so the
    // route registration it does (or skips) is what the test sees.
    const setupAuditAppPlugin = (auditApp: boolean) => {
      hasPremiumFeature.mockImplementation(
        (feature) => auditApp || feature !== "audit_app",
      );
      setupEnterpriseOnlyPlugin("audit_app");
    };

    it("does not register MCP analytics without the audit_app feature", async () => {
      setupAuditAppPlugin(false);

      setup({
        initialRoute: Urls.monitorAiAuditingMcp(),
        tokenFeatures: { audit_app: false, ai_controls: true },
      });

      expect(await screen.findByLabelText("error page")).toBeInTheDocument();
      expect(
        screen.queryByRole("heading", { name: "MCP analytics" }),
      ).not.toBeInTheDocument();
    });

    it("registers MCP analytics with the audit_app feature", async () => {
      setupAuditAppPlugin(true);

      setup({
        initialRoute: Urls.monitorAiAuditingMcp(),
        tokenFeatures: { audit_app: true, ai_controls: true },
      });

      expect(
        await screen.findByRole("heading", { name: "MCP analytics" }),
      ).toBeInTheDocument();
      expect(await screen.findByText("MCP usage page")).toBeInTheDocument();
      expect(screen.queryByLabelText("error page")).not.toBeInTheDocument();
    });
  });

  describe("Tools sections (migrated from /admin/tools)", () => {
    it.each([["/monitor/logs"], ["/monitor/logs/levels"]])(
      "renders the Logs section at %s",
      async (initialRoute) => {
        setup({ initialRoute });

        expect(await screen.findByTestId("logs-page")).toBeInTheDocument();
      },
    );

    it.each([["/monitor/jobs"], ["/monitor/jobs/sync"]])(
      "renders the Jobs section at %s",
      async (initialRoute) => {
        setup({ initialRoute });

        expect(await screen.findByTestId("jobs-page")).toBeInTheDocument();
      },
    );

    it.each([
      ["/monitor/model-persistence-log"],
      ["/monitor/model-persistence-log/9"],
    ])(
      "renders the Model persistence log section at %s",
      async (initialRoute) => {
        setup({ initialRoute });

        expect(
          await screen.findByTestId("model-persistence-log-page"),
        ).toBeInTheDocument();
      },
    );

    it("renders the Erroring questions upsell at /monitor/errors without the audit_app feature", async () => {
      setup({ initialRoute: "/monitor/errors" });

      expect(await screen.findByTestId("errors-upsell")).toBeInTheDocument();
    });
  });

  describe("Tasks section route branches", () => {
    it.each([
      ["/monitor/tasks", "task-list-page"],
      ["/monitor/tasks/list", "task-list-page"],
      ["/monitor/tasks/list/42", "task-details-page"],
      ["/monitor/tasks/runs", "task-runs-page"],
      ["/monitor/tasks/runs/7", "task-run-details-page"],
    ])("mounts %s", async (route, testId) => {
      setup({ initialRoute: route });

      expect(await screen.findByTestId(testId)).toBeInTheDocument();
    });
  });

  describe("Notifications section route branches", () => {
    it.each([["/monitor/notifications"], ["/monitor/notifications/13"]])(
      "mounts %s",
      async (route) => {
        setup({ initialRoute: route });

        expect(
          await screen.findByTestId("notifications-page"),
        ).toBeInTheDocument();
      },
    );
  });

  describe("getMonitorRedirects (legacy Admin Tools URLs)", () => {
    it.each([
      ["/admin/tools/tasks", "task-list-page"],
      ["/admin/tools/tasks/list", "task-list-page"],
      ["/admin/tools/tasks/list/42", "task-details-page"],
      ["/admin/tools/tasks/runs", "task-runs-page"],
      ["/admin/tools/tasks/runs/7", "task-run-details-page"],
      ["/admin/tools/jobs", "jobs-page"],
      ["/admin/tools/jobs/sync", "jobs-page"],
      ["/admin/tools/logs", "logs-page"],
      ["/admin/tools/logs/levels", "logs-page"],
      ["/admin/tools/errors", "errors-upsell"],
      ["/admin/tools/model-caching", "model-persistence-log-page"],
      ["/admin/tools/model-caching/9", "model-persistence-log-page"],
      ["/admin/tools/notifications", "notifications-page"],
      ["/admin/tools/notifications/13", "notifications-page"],
    ])("redirects %s into the Monitor space", async (route, testId) => {
      setup({ initialRoute: route });

      expect(await screen.findByTestId(testId)).toBeInTheDocument();
    });

    it("redirects the legacy /admin/tools index into the Monitor space", async () => {
      setup({ initialRoute: "/admin/tools" });

      expect(await screen.findByText(UPSELL_TITLE)).toBeInTheDocument();
    });
  });
});
