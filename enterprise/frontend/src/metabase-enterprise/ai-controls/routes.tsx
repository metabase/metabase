import { Route, registerPagePrefetch } from "metabase/router";

import {
  RequireMcpEnabled,
  RequireMetabotConfigured,
} from "./components/RequireMetabotConfigured";
import { PATHS, adminAiPath, tenantPromptPath } from "./paths";

/**
 * The AI settings pages, each in its own chunk.
 *
 * The fourteen loaders below resolve to six page modules, and those six share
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

const metabotToolsAccessPage = () =>
  import(
    /* webpackChunkName: "metabot-tools-access" */ "./pages/MetabotToolsAccessPage"
  ).then(({ MetabotToolsAccessPage }) => ({
    Component: MetabotToolsAccessPage,
  }));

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

const tenantChatPromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ TenantChatPromptPage }) => ({
    Component: TenantChatPromptPage,
  }));

const tenantNaturalLanguagePromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ TenantNaturalLanguagePromptPage }) => ({
    Component: TenantNaturalLanguagePromptPage,
  }));

const tenantSqlGenerationPromptPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ TenantSqlGenerationPromptPage }) => ({
    Component: TenantSqlGenerationPromptPage,
  }));

const metabotSystemPromptsUpsellPage = () =>
  import(
    /* webpackChunkName: "metabot-system-prompts" */ "./pages/MetabotSystemPromptsPage"
  ).then(({ MetabotSystemPromptsUpsellPage }) => ({
    Component: MetabotSystemPromptsUpsellPage,
  }));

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
  registerPagePrefetch(
    adminAiPath(PATHS.metabotToolsAccess),
    metabotToolsAccessPage,
  );
  registerPagePrefetch(adminAiPath(PATHS.usageLimits), metabotUsageLimitsPage);
  registerPagePrefetch(
    adminAiPath(PATHS.customization),
    metabotCustomizationPage,
  );
  registerPagePrefetch(adminAiPath(PATHS.systemPrompts), metabotChatPromptPage);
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
        key="metabot-tools-access"
        path={PATHS.metabotToolsAccess}
        lazy={metabotToolsAccessPage}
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
        key="system-prompts-metabot-chat-tenant"
        path={tenantPromptPath(PATHS.chatPrompt, ":tenantId")}
        lazy={tenantChatPromptPage}
      />
      <Route
        key="system-prompts-natural-language-queries"
        path={PATHS.naturalLanguagePrompt}
        lazy={naturalLanguagePromptPage}
      />
      <Route
        key="system-prompts-natural-language-queries-tenant"
        path={tenantPromptPath(PATHS.naturalLanguagePrompt, ":tenantId")}
        lazy={tenantNaturalLanguagePromptPage}
      />
      <Route
        key="system-prompts-sql-generation"
        path={PATHS.sqlGenerationPrompt}
        lazy={sqlGenerationPromptPage}
      />
      <Route
        key="system-prompts-sql-generation-tenant"
        path={tenantPromptPath(PATHS.sqlGenerationPrompt, ":tenantId")}
        lazy={tenantSqlGenerationPromptPage}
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
