import {
  type UrlStateConfig,
  parsePage,
  parseQuery,
} from "metabase/common/hooks/use-url-state";

type TenantsUrlState = {
  query: string;
  page: number;
};

export const urlStateConfig: UrlStateConfig<TenantsUrlState> = {
  parse: ({ query, page }) => ({
    query: parseQuery(query),
    page: parsePage(page),
  }),
  serialize: ({ query, page }) => ({
    // `parse` trims, so an untrimmed URL would remove a space while the admin types
    query: query.trim() || undefined,
    page: page === 0 ? undefined : String(page),
  }),
};
