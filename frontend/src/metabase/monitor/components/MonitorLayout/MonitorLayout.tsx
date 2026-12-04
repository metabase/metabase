import type { ReactNode } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import { useListCollectionsTreeQuery } from "metabase/api";
import { isInstanceAnalyticsCollection } from "metabase/common/collections/utils";
import { useHasTokenFeature } from "metabase/common/hooks";
import {
  type MonitorSection,
  trackMonitorSectionClicked,
} from "metabase/common/monitor/analytics";
import {
  canAccessAiAuditing,
  canAccessAlertsManagement,
  canAccessApiKeyUsage,
  canAccessContentDiagnostics,
  canAccessDependencyDiagnostics,
  canAccessMonitoringTools,
  canAccessSessionManagement,
} from "metabase/common/monitor/selectors";
import { useUserKeyValue } from "metabase/current-user";
import {
  AreaLayout,
  AreaTab,
  AreaTabGroup,
} from "metabase/nav/components/AreaLayout";
import { PLUGIN_DATA_APPS, PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Outlet, useLocation } from "metabase/router";
import { FixedSizeIcon, Flex } from "metabase/ui";
import * as Urls from "metabase/urls";

import { MonitorContent } from "./MonitorContent";

type ActiveSection = MonitorSection | "usage-analytics" | null;

function getActiveSection(pathname: string): ActiveSection {
  return match(pathname)
    .returnType<ActiveSection>()
    .with(
      P.string.startsWith(Urls.dependencyDiagnostics()),
      () => "diagnostics",
    )
    .with(
      P.string.startsWith(Urls.contentDiagnostics()),
      () => "content-diagnostics",
    )
    .with(
      P.string.startsWith(Urls.monitorErroringQuestions()),
      () => "erroring-questions",
    )
    .with(P.string.startsWith(Urls.monitorNotifications()), () => "alerts")
    .with(P.string.startsWith(Urls.monitorTasks()), () => "tasks")
    .with(P.string.startsWith(Urls.monitorJobs()), () => "jobs")
    .with(P.string.startsWith(Urls.monitorLogs()), () => "logs")
    .with(
      P.string.startsWith(Urls.monitorModelPersistenceLog()),
      () => "model-caching",
    )
    .with(P.string.startsWith(Urls.monitorApiKeyUsage()), () => "api-key-usage")
    .with(
      P.string.startsWith(Urls.monitorSessions()),
      () => "session-management",
    )
    .with(
      P.string.startsWith(Urls.monitorAiAuditingMcp()),
      () => "ai-auditing-mcp",
    )
    .with(
      P.string.startsWith(Urls.monitorAiAuditingCli()),
      () => "ai-auditing-cli",
    )
    .with(
      P.string.startsWith(Urls.monitorAiAuditingDataApps()),
      () => "ai-auditing-data-apps",
    )
    .with(
      P.string.startsWith(Urls.monitorAiAuditingConversations()),
      () => "ai-auditing-conversations",
    )
    .with(
      P.string.startsWith(Urls.monitorAiAuditingUsage()),
      () => "ai-auditing-usage-stats",
    )
    .with(
      P.string.startsWith(Urls.monitorUsageAnalytics()),
      () => "usage-analytics",
    )
    .otherwise(() => null);
}

export function MonitorLayout() {
  return (
    <MonitorArea>
      <MonitorContent>
        <Outlet />
      </MonitorContent>
    </MonitorArea>
  );
}

/**
 * PROTOTYPE: Monitor's nav on its own, for Usage analytics content (dashboards,
 * questions, collections) shown at its usual URL, so it stays in Monitor.
 */
export function MonitorNavbar() {
  return <MonitorArea activeSectionOverride="usage-analytics" />;
}

function MonitorArea({
  activeSectionOverride,
  children,
}: {
  activeSectionOverride?: ActiveSection;
  children?: ReactNode;
}) {
  const {
    value: _isNavbarOpened,
    setValue: setIsNavbarOpened,
    isLoading: isLoadingNavbarKey,
  } = useUserKeyValue({
    namespace: "monitor",
    key: "isNavbarOpened",
  });
  const isNavbarOpened = _isNavbarOpened !== false;

  const { pathname } = useLocation();
  const hasDependenciesFeature = useHasTokenFeature("dependencies");
  const hasContentDiagnosticsFeature = useHasTokenFeature(
    "content_diagnostics",
  );
  const hasAuditAppFeature = useHasTokenFeature("audit_app");
  const hasAiControlsFeature = useHasTokenFeature("ai_controls");
  const hasSessionManagementFeature = useHasTokenFeature("session-management");
  const canAccessDependencyDiagnosticsPage = useSelector(
    canAccessDependencyDiagnostics,
  );
  const canAccessContentDiagnosticsPage = useSelector(
    canAccessContentDiagnostics,
  );
  const canAccessTools = useSelector(canAccessMonitoringTools);
  const canAccessAlerts = useSelector(canAccessAlertsManagement);
  const canAccessSessions = useSelector(canAccessSessionManagement);
  const canAccessAiAuditingTab = useSelector(canAccessAiAuditing);
  const canAccessApiKeyUsageTab = useSelector(canAccessApiKeyUsage);

  const activeSection = activeSectionOverride ?? getActiveSection(pathname);

  // Same args as the main nav's tree, so this reuses its cached response.
  const { data: collections = [] } = useListCollectionsTreeQuery({
    "exclude-other-user-collections": true,
    "exclude-archived": true,
    "include-library": true,
  });
  const usageAnalyticsCollection = collections.find(
    isInstanceAnalyticsCollection,
  );

  const hasContentManagement =
    canAccessDependencyDiagnosticsPage ||
    canAccessContentDiagnosticsPage ||
    canAccessTools ||
    canAccessAlerts ||
    usageAnalyticsCollection != null;
  const hasLogsAndActivity = canAccessTools;

  const upperNav = (
    <>
      {hasContentManagement && (
        <AreaTabGroup
          label={t`Content management`}
          showLabel={isNavbarOpened}
          mb="lg"
        >
          {canAccessDependencyDiagnosticsPage && (
            <AreaTab
              label={t`Dependency diagnostics`}
              icon="search_check"
              to={Urls.dependencyDiagnostics()}
              isSelected={activeSection === "diagnostics"}
              showLabel={isNavbarOpened}
              isGated={!hasDependenciesFeature}
              onClick={() => trackMonitorSectionClicked("diagnostics")}
            />
          )}
          {canAccessContentDiagnosticsPage && (
            <AreaTab
              label={t`Content diagnostics`}
              icon="document"
              to={Urls.contentDiagnostics()}
              isSelected={activeSection === "content-diagnostics"}
              showLabel={isNavbarOpened}
              isGated={!hasContentDiagnosticsFeature}
              onClick={() => trackMonitorSectionClicked("content-diagnostics")}
            />
          )}
          {canAccessTools && (
            <AreaTab
              label={t`Erroring questions`}
              icon="warning_round"
              to={Urls.monitorErroringQuestions()}
              isSelected={activeSection === "erroring-questions"}
              showLabel={isNavbarOpened}
              isGated={!hasAuditAppFeature}
              onClick={() => trackMonitorSectionClicked("erroring-questions")}
            />
          )}
          {canAccessAlerts && (
            <AreaTab
              label={t`Alerts management`}
              icon="bell"
              to={Urls.monitorNotifications()}
              isSelected={activeSection === "alerts"}
              showLabel={isNavbarOpened}
              onClick={() => trackMonitorSectionClicked("alerts")}
            />
          )}
          {usageAnalyticsCollection && (
            <AreaTab
              label={usageAnalyticsCollection.name}
              icon="audit"
              to={Urls.monitorUsageAnalytics()}
              isSelected={activeSection === "usage-analytics"}
              showLabel={isNavbarOpened}
            />
          )}
        </AreaTabGroup>
      )}
      {hasLogsAndActivity && (
        <AreaTabGroup
          label={t`Logs and activity`}
          showLabel={isNavbarOpened}
          mb="lg"
        >
          <AreaTab
            label={t`Background tasks`}
            icon="clipboard"
            to={Urls.monitorTasks()}
            isSelected={activeSection === "tasks"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("tasks")}
          />
          <AreaTab
            label={t`Scheduled jobs`}
            icon="clock"
            to={Urls.monitorJobs()}
            isSelected={activeSection === "jobs"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("jobs")}
          />
          <AreaTab
            label={t`Application logs`}
            icon="audit"
            to={Urls.monitorLogs()}
            isSelected={activeSection === "logs"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("logs")}
          />
          <AreaTab
            label={t`Model persistence log`}
            icon="bolt"
            to={Urls.monitorModelPersistenceLog()}
            isSelected={activeSection === "model-caching"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("model-caching")}
          />
          {canAccessSessions && (
            <AreaTab
              label={t`Session management`}
              icon="group"
              to={Urls.monitorSessions()}
              isSelected={activeSection === "session-management"}
              showLabel={isNavbarOpened}
              isGated={!hasSessionManagementFeature}
              onClick={() => trackMonitorSectionClicked("session-management")}
            />
          )}
          {canAccessApiKeyUsageTab && (
            <AreaTab
              label={t`API key usage`}
              icon="key"
              to={Urls.monitorApiKeyUsage()}
              isSelected={activeSection === "api-key-usage"}
              showLabel={isNavbarOpened}
              isGated={!hasAuditAppFeature}
              onClick={() => trackMonitorSectionClicked("api-key-usage")}
            />
          )}
        </AreaTabGroup>
      )}
      {canAccessAiAuditingTab && hasAuditAppFeature && (
        <AreaTabGroup label={t`AI Auditing`} showLabel={isNavbarOpened}>
          <AreaTab
            label={t`Usage stats`}
            icon="lineandbar"
            to={Urls.monitorAiAuditingUsage()}
            isSelected={activeSection === "ai-auditing-usage-stats"}
            showLabel={isNavbarOpened}
            isGated={!hasAiControlsFeature}
            onClick={() =>
              trackMonitorSectionClicked("ai-auditing-usage-stats")
            }
          />
          {hasAiControlsFeature && (
            <AreaTab
              label={t`Conversations`}
              icon="comment"
              to={Urls.monitorAiAuditingConversations()}
              isSelected={activeSection === "ai-auditing-conversations"}
              showLabel={isNavbarOpened}
              onClick={() =>
                trackMonitorSectionClicked("ai-auditing-conversations")
              }
            />
          )}
          <AreaTab
            label={t`MCP analytics`}
            icon="mcp"
            to={Urls.monitorAiAuditingMcp()}
            isSelected={activeSection === "ai-auditing-mcp"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("ai-auditing-mcp")}
          />
          <AreaTab
            label={t`CLI analytics`}
            icon="code_block"
            to={Urls.monitorAiAuditingCli()}
            isSelected={activeSection === "ai-auditing-cli"}
            showLabel={isNavbarOpened}
            onClick={() => trackMonitorSectionClicked("ai-auditing-cli")}
          />
          {PLUGIN_DATA_APPS.isEnabled && (
            <AreaTab
              label={t`Data app analytics`}
              icon="app"
              to={Urls.monitorAiAuditingDataApps()}
              isSelected={activeSection === "ai-auditing-data-apps"}
              showLabel={isNavbarOpened}
              onClick={() =>
                trackMonitorSectionClicked("ai-auditing-data-apps")
              }
            />
          )}
        </AreaTabGroup>
      )}
    </>
  );

  return (
    <AreaLayout
      logo={
        <Flex
          bdrs="50%"
          bg="background_surface-brand-subtle"
          w="2rem"
          h="2rem"
          align="center"
          justify="center"
        >
          <FixedSizeIcon name="pulse" size={14} c="core-brand" />
        </Flex>
      }
      testId="monitor-nav"
      isLoading={isLoadingNavbarKey}
      isNavbarOpened={isNavbarOpened}
      onNavbarToggle={setIsNavbarOpened}
      headerControls={<PLUGIN_REMOTE_SYNC.AppBarControls />}
      upperNav={upperNav}
    >
      {children}
    </AreaLayout>
  );
}
