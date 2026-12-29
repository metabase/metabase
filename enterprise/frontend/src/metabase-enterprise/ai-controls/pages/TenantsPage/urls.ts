import * as Urls from "metabase/urls";
import type { Tenant } from "metabase-types/api";

/** The path of the list of tenants, relative to the AI settings. */
export const TENANTS_PATH = "tenants";

/** The list of tenants. `search` is its query string, which holds the search and the page. */
export const tenantsUrl = (search = "") =>
  `${Urls.adminAiSettings()}/${TENANTS_PATH}${search}`;

/** The page of one tenant. It carries the query string of the list, for the way back. */
export const tenantUrl = (tenantId: Tenant["id"], search = "") =>
  `${tenantsUrl()}/${tenantId}${search}`;
