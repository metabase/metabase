import fetchMock from "fetch-mock";

import type { Tenant } from "metabase-types/api";

export const setupTenantEntpoints = (tenants: Tenant[]) => {
  // Registered before the list route so a single-tenant GET answers with the
  // tenant itself rather than a list envelope.
  tenants.forEach((tenant) =>
    fetchMock.get(`path:/api/ee/tenant/${tenant.id}`, tenant),
  );
  fetchMock.get(
    /\/api\/ee\/tenant/,
    { data: tenants, total: tenants.length, limit: null, offset: null },
    { name: "tenants" },
  );
};

/** Call before `setupTenantEntpoints`, whose list route also matches the path of a single tenant. */
export const setupMissingTenantEndpoint = (id: Tenant["id"]) => {
  fetchMock.get(`path:/api/ee/tenant/${id}`, {
    status: 404,
    body: "Not found.",
  });
};

/** Answer the tenant list the way the server does, with a search and pages. */
export function setupPagedTenantsEndpoint(tenants: Tenant[]) {
  setupTenantEntpoints(tenants);
  fetchMock.modifyRoute("tenants", {
    response: ({ url }) => {
      const { searchParams } = new URL(url, "http://localhost");
      const query = searchParams.get("query") ?? "";
      const limit = Number(searchParams.get("limit"));
      const offset = Number(searchParams.get("offset"));
      const matches = tenants.filter((tenant) =>
        tenant.name.toLowerCase().includes(query.toLowerCase()),
      );
      return {
        data: matches.slice(offset, offset + limit),
        total: matches.length,
        limit,
        offset,
      };
    },
  });
}
