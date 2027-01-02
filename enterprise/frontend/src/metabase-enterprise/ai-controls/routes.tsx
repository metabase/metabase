import { Route, registerPagePrefetch } from "metabase/router";
import * as Urls from "metabase/urls";

import {
  RequireMcpEnabled,
  RequireMetabotConfigured,
} from "./components/RequireMetabotConfigured";
import { TENANTS_PATH } from "./pages/TenantsPage/urls";

/**
 * The AI settings pages, each in its own chunk.
 *
 * The twelve loaders below resolve to six page modules, and those six share
 * little of their weight, so one chunk for the section would make a
 * visit to any single tab pay for all of them.
 *
 * The gates are not split. They redirect away when their feature is off, so
 * splitting them would put a fetch in front of a redirect that renders nothing.
 */
const aiFeatureAccessPage = () =>
  import(
    /* webpackChunkName: "ai-feature-access" */ "./pages/AiFeatureAccessPage"
  ).then(({ AiFeatureAccessPage }) => ({ Component: AiFeatureAccessPage }));

const aiFeatureAccessUpsellPage = () =>
  import(
    /* webpackChunkName: "ai-feature-access" */ "./pages/AiFeatureAccessPage"
  ).then(({ AiFeatureAccessUpsellPage }) => ({
    Component: AiFeatureAccessUpsellPage,
  }));

const mcpToolsAccessPage = () =>
  import(
    /* webpackChunkName: "mcp-tools-access" */ "./pages/McpToolsAccessPage"
  ).then(({ McpToolsAccessPage }) => ({ Component: McpToolsAccessPage }));

const metabotUsageLimitsPage = () =>
  import(
    /* webpackChunkName: "metabot-usage-limits" */ "./pages/MetabotUsageLimitsPage"
  ).then(({ MetabotUsageLimitsPage }) => ({
    Component: MetabotUsageLimitsPage,
  }));

const metabotCustomizationPage = () =>
  import(
    /* webpackChunkName: "metabot-customization" */ "./pages/MetabotCustomizationPage"
  ).then(({ MetabotCustomizationPage }) => ({
    Component: MetabotCustomizationPage,
  }));

const metabotCustomizationUpsellPage = () =>
  import(
    /* webpackChunkName: "metabot-customization" */ "./pages/MetabotCustomizationPage"
  ).then(({ MetabotCustomizationUpsellPage }) => ({
    Component: MetabotCustomizationUpsellPage,
  }));

const metabotChatPromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ MetabotChatPromptPage }) => ({ Component: MetabotChatPromptPage }));

const naturalLanguagePromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ NaturalLanguagePromptPage }) => ({
    Component: NaturalLanguagePromptPage,
  }));

const sqlGenerationPromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ SqlGenerationPromptPage }) => ({
    Component: SqlGenerationPromptPage,
  }));

const metabotSystemPromptsUpsellPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ MetabotSystemPromptsUpsellPage }) => ({
    Component: MetabotSystemPromptsUpsellPage,
  }));

const tenantsPage = () =>
  import(/* webpackChunkName: "metabot-tenants" */ "./pages/TenantsPage").then(
    ({ TenantsPage }) => ({ Component: TenantsPage }),
  );

const tenantPage = () =>
  import(/* webpackChunkName: "metabot-tenants" */ "./pages/TenantsPage").then(
    ({ TenantPage }) => ({ Component: TenantPage }),
  );

/**
 * One spelling of each path, used by the routes below and by the prefetch
 * registrations. The registry matches a hovered link against a literal prefix,
 * so a segment renamed in only one of the two places would stop prefetching
 * without failing anything.
 */
const PATHS = {
  featureAccess: "usage-controls/ai-feature-access",
  mcpToolsAccess: "usage-controls/mcp-tools-access",
  usageLimits: "usage-controls/ai-usage-limits",
  customization: "customization",
  systemPrompts: "system-prompts",
  chatPrompt: "system-prompts/metabot-chat",
  naturalLanguagePrompt: "system-prompts/natural-language-queries",
  sqlGenerationPrompt: "system-prompts/sql-generation",
  tenants: TENANTS_PATH,
} as const;

const adminAiPath = (path: string) => `${Urls.adminAiSettings()}/${path}`;

/**
 * Hovering an AI settings tab starts its fetch, so the chunk is usually in hand
 * by the time the click lands.
 *
 * Called from the licensed branch of `initializePlugin`, so only the pages this
 * instance mounts are registered. A registration is also what the background pass
 * reads, and fetching a page nobody can reach would spend a download on nothing.
 *
 * The three system prompt tabs are one module, which is why the prefix they share
 * is registered once.
 */
export function registerAiControlsPagePrefetch(): void {
  registerPagePrefetch(adminAiPath(PATHS.featureAccess), aiFeatureAccessPage);
  registerPagePrefetch(adminAiPath(PATHS.mcpToolsAccess), mcpToolsAccessPage);
  registerPagePrefetch(adminAiPath(PATHS.usageLimits), metabotUsageLimitsPage);
  registerPagePrefetch(
    adminAiPath(PATHS.customization),
    metabotCustomizationPage,
  );
  registerPagePrefetch(adminAiPath(PATHS.systemPrompts), metabotChatPromptPage);
  registerPagePrefetch(adminAiPath(PATHS.tenants), tenantsPage);
}

/**
 * The tabs an instance without the license mounts. There is no usage limits tab
 * among them, so nothing registers that path here.
 */
export function registerAiControlsUpsellPagePrefetch(): void {
  registerPagePrefetch(
    adminAiPath(PATHS.featureAccess),
    aiFeatureAccessUpsellPage,
  );
  registerPagePrefetch(
    adminAiPath(PATHS.customization),
    metabotCustomizationUpsellPage,
  );
  registerPagePrefetch(
    adminAiPath(PATHS.systemPrompts),
    metabotSystemPromptsUpsellPage,
  );
}

export function getAiControlsRoutes() {
  return (
    <Route element={<RequireMetabotConfigured />}>
      <Route
        key="ai-feature-access"
        path={PATHS.featureAccess}
        lazy={aiFeatureAccessPage}
      />
      <Route
        key="ai-usage-limits"
        path={PATHS.usageLimits}
        lazy={metabotUsageLimitsPage}
      />
      <Route
        key="customization"
        path={PATHS.customization}
        lazy={metabotCustomizationPage}
      />
      <Route
        key="system-prompts-metabot-chat"
        path={PATHS.chatPrompt}
        lazy={metabotChatPromptPage}
      />
      <Route
        key="system-prompts-natural-language-queries"
        path={PATHS.naturalLanguagePrompt}
        lazy={naturalLanguagePromptPage}
      />
      <Route
        key="system-prompts-sql-generation"
        path={PATHS.sqlGenerationPrompt}
        lazy={sqlGenerationPromptPage}
      />
      <Route key="tenants" path={PATHS.tenants} lazy={tenantsPage} />
      <Route
        key="tenant"
        path={`${PATHS.tenants}/:tenantId`}
        lazy={tenantPage}
      />
    </Route>
  );
}

export function getMcpToolsAccessRoutes() {
  return (
    <Route element={<RequireMcpEnabled />}>
      <Route
        key="mcp-tools-access"
        path={PATHS.mcpToolsAccess}
        lazy={mcpToolsAccessPage}
      />
    </Route>
  );
}

export function getAiControlsUpsellRoutes() {
  return (
    <>
      <Route
        key="ai-feature-access"
        path={PATHS.featureAccess}
        lazy={aiFeatureAccessUpsellPage}
      />
      <Route
        key="customization"
        path={PATHS.customization}
        lazy={metabotCustomizationUpsellPage}
      />
      <Route
        key="system-prompts"
        path={PATHS.chatPrompt}
        lazy={metabotSystemPromptsUpsellPage}
      />
    </>
  );
}
