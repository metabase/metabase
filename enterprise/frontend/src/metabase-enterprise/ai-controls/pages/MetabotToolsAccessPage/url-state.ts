import {
  type UrlStateConfig,
  getFirstParamValue,
  parsePage,
  parseQuery,
} from "metabase/common/hooks/use-url-state";
import type { Tenant } from "metabase-types/api";

export type ToolsAccessTab =
  | "user-groups"
  | "tenant-groups"
  | "specific-tenants";

export type ToolsAccessUrlState = {
  tab: ToolsAccessTab;
  /** A key of `DESIGNS`, or any other text from the URL. */
  design: string;
  /** The tenant whose tools are open, or null for none. */
  tenant: Tenant["id"] | null;
  query: string;
  page: number;
};

function parseTab(value: string | null | undefined): ToolsAccessTab {
  return value === "user-groups" || value === "tenant-groups"
    ? value
    : "specific-tenants";
}

function parseTenantId(value: string | null | undefined): number | null {
  const id = Number(value);
  return Number.isInteger(id) && id > 0 ? id : null;
}

export const urlStateConfig: UrlStateConfig<ToolsAccessUrlState> = {
  parse: ({ tab, design, tenant, query, page }) => ({
    tab: parseTab(getFirstParamValue(tab)),
    design: getFirstParamValue(design) ?? "",
    tenant: parseTenantId(getFirstParamValue(tenant)),
    query: parseQuery(query),
    page: parsePage(page),
  }),
  serialize: ({ tab, design, tenant, query, page }) => ({
    tab: tab === "specific-tenants" ? undefined : tab,
    design: design || undefined,
    tenant: tenant === null ? undefined : String(tenant),
    // `parse` trims, so an untrimmed URL would remove a space while the admin types
    query: query.trim() || undefined,
    page: page === 0 ? undefined : String(page),
  }),
};
