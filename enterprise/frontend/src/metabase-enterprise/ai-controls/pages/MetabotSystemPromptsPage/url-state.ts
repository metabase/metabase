import {
  type UrlStateConfig,
  getFirstParamValue,
  parsePage,
  parseQuery,
} from "metabase/common/hooks/use-url-state";

export type SystemPromptTab = "all-users" | "specific-tenants";

type SystemPromptUrlState = {
  tab: SystemPromptTab;
  query: string;
  page: number;
};

export const urlStateConfig: UrlStateConfig<SystemPromptUrlState> = {
  parse: ({ tab, query, page }) => ({
    tab:
      getFirstParamValue(tab) === "specific-tenants"
        ? "specific-tenants"
        : "all-users",
    query: parseQuery(query),
    page: parsePage(page),
  }),
  serialize: ({ tab, query, page }) => ({
    tab: tab === "all-users" ? undefined : tab,
    // `parse` trims, so an untrimmed URL would remove a space while the admin types
    query: query.trim() || undefined,
    page: page === 0 ? undefined : String(page),
  }),
};
