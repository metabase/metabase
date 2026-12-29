import * as Urls from "metabase/urls";
import type { Tenant } from "metabase-types/api";

/**
 * One spelling of each path, used by the routes and by the prefetch
 * registrations. The registry matches a hovered link against a literal prefix,
 * so a segment renamed in only one of the two places would stop prefetching
 * without failing anything.
 */
export const PATHS = {
  featureAccess: "usage-controls/ai-feature-access",
  mcpToolsAccess: "usage-controls/mcp-tools-access",
  metabotToolsAccess: "usage-controls/metabot-tools-access",
  usageLimits: "usage-controls/ai-usage-limits",
  customization: "customization",
  systemPrompts: "system-prompts",
  chatPrompt: "system-prompts/metabot-chat",
  naturalLanguagePrompt: "system-prompts/natural-language-queries",
  sqlGenerationPrompt: "system-prompts/sql-generation",
} as const;

export const adminAiPath = (path: string) =>
  `${Urls.adminAiSettings()}/${path}`;

/** The page that edits the text of one tenant. `promptPath` is the path of a system prompt page. */
export const tenantPromptPath = (
  promptPath: string,
  tenantId: Tenant["id"] | ":tenantId",
) => `${promptPath}/tenants/${tenantId}`;

/**
 * The way back from the page of `tenantPromptPath` to the list it was opened from.
 * That page carries the query string of the list, which holds the tab, the search and the page.
 */
export const tenantPromptListPath = (promptPath: string, search: string) =>
  `${promptPath}${search || "?tab=specific-tenants"}`;
