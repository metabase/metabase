import fetchMock from "fetch-mock";

import { getNextId } from "__support__/utils";
import type {
  Dashboard,
  DashboardId,
  DashboardQueryMetadata,
  FieldId,
  FieldValue,
  GetPublicDashboard,
  ParameterId,
  ParameterValues,
} from "metabase-types/api";
import { createMockDashboard } from "metabase-types/api/mocks";
import { isObject } from "metabase-types/guards";

export function setupDashboardEndpoints(
  dashboard: Dashboard,
  { delay }: { delay?: number } = {},
) {
  fetchMock.get(`path:/api/dashboard/${dashboard.id}`, dashboard, { delay });
  fetchMock.put(`path:/api/dashboard/${dashboard.id}`, async (call) => {
    const lastCall = fetchMock.callHistory.lastCall(call.url);
    return createMockDashboard(await lastCall?.request?.json());
  });
}

/**
 * Serves the dashboard from a store that only the PUT handler changes, the way
 * the backend stores an update: PUT merges the request body into the
 * dashboard. The stored dashcards stay as they are, because the request does
 * not hydrate their cards.
 *
 * Register it before `setupDashboardEndpoints`: fetch-mock answers with the
 * first route that matches.
 */
export function setupDashboardStoreEndpoints(dashboard: Dashboard) {
  let storedDashboard = dashboard;
  fetchMock.get(`path:/api/dashboard/${dashboard.id}`, () => storedDashboard, {
    name: `dashboard-store-${dashboard.id}-get`,
  });
  fetchMock.put(
    `path:/api/dashboard/${dashboard.id}`,
    (call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      storedDashboard = Object.assign(
        {},
        storedDashboard,
        isObject(body) ? body : {},
        { dashcards: storedDashboard.dashcards },
      );
      return storedDashboard;
    },
    { name: `dashboard-store-${dashboard.id}-put` },
  );
}

export function setupAutoDashboardEndpoints(
  dashboard: Dashboard,
  metadata: DashboardQueryMetadata,
) {
  fetchMock.get(
    `path:/api/automagic-dashboards/table/${dashboard.id}`,
    dashboard,
  );
  fetchMock.get(
    `path:/api/automagic-dashboards/table/${dashboard.id}/query_metadata`,
    metadata,
  );
  fetchMock.post(`path:/api/dashboard/save`, dashboard);
}

export function setupDashboardCreateEndpoint(dashboard: Partial<Dashboard>) {
  fetchMock.post(
    `path:/api/dashboard`,
    createMockDashboard({
      id: getNextId(),
      ...dashboard,
    }),
  );
}

export function setupDashboardQueryMetadataEndpoint(
  dashboard: Dashboard,
  metadata: DashboardQueryMetadata,
  { delay }: { delay?: number } = {},
) {
  fetchMock.get(
    `path:/api/dashboard/${dashboard.id}/query_metadata`,
    metadata,
    {
      delay,
    },
  );
}

export function setupDashboardsEndpoints(dashboards: Dashboard[]) {
  fetchMock.get("path:/api/dashboard", dashboards);
  dashboards.forEach((dashboard) => setupDashboardEndpoints(dashboard));
}

export function setupDashboardNotFoundEndpoint(dashboard: Dashboard) {
  fetchMock.get(`path:/api/dashboard/${dashboard.id}`, 404);
}

export function setupDashboardPublicLinkEndpoints(dashboardId: DashboardId) {
  fetchMock.post(`path:/api/dashboard/${dashboardId}/public_link`, {
    id: dashboardId,
    uuid: "mock-uuid",
  });
  fetchMock.delete(`path:/api/dashboard/${dashboardId}/public_link`, {
    id: dashboardId,
  });
}

export function setupListPublicDashboardsEndpoint(
  publicDashboards: GetPublicDashboard[],
) {
  fetchMock.get("path:/api/dashboard/public", publicDashboards);
}

export function setupValidFilterFieldsEndpoint(
  filteringIdsByFilteredId: Record<FieldId, FieldId[]>,
) {
  fetchMock.get(
    "path:/api/dashboard/params/valid-filter-fields",
    filteringIdsByFilteredId,
  );
}

/**
 * Without `parameterId`, answers for every parameter of the dashboard, such as one created in the test.
 */
type DashboardParameterBasePathOpts = {
  /** Embedded dashboards serve the same endpoints under `/api/embed/dashboard`, with the token as `dashboardId`. */
  basePath?: string;
};

export function setupDashboardParameterValuesEndpoint({
  dashboardId,
  parameterId,
  parameterValues,
  basePath = "/api/dashboard",
}: {
  dashboardId: DashboardId;
  parameterId?: ParameterId;
  parameterValues: ParameterValues;
} & DashboardParameterBasePathOpts) {
  fetchMock.get(
    parameterId != null
      ? `path:${basePath}/${dashboardId}/params/${parameterId}/values`
      : `express:${basePath}/${dashboardId}/params/:parameterId/values`,
    parameterValues,
  );
}

/**
 * Like the real API, returns the values whose value or display value contains the search query, ignoring case.
 * Without `parameterId`, answers for every parameter of the dashboard.
 */
export function setupDashboardParameterSearchEndpoint({
  dashboardId,
  parameterId,
  parameterValues,
  basePath = "/api/dashboard",
}: {
  dashboardId: DashboardId;
  parameterId?: ParameterId;
  parameterValues: ParameterValues;
} & DashboardParameterBasePathOpts) {
  fetchMock.get(
    parameterId != null
      ? `begin:http://localhost${basePath}/${dashboardId}/params/${parameterId}/search/`
      : `express:${basePath}/${dashboardId}/params/:parameterId/search/:query`,
    ({ url }) => {
      const query = decodeURIComponent(
        new URL(url).pathname.split("/").pop() ?? "",
      ).toLowerCase();
      return {
        ...parameterValues,
        values: parameterValues.values.filter((row) =>
          row.some((value) => String(value).toLowerCase().includes(query)),
        ),
      };
    },
  );
}

/**
 * Like the real API, returns the remapped value for a known value, and the value alone otherwise.
 */
export function setupDashboardParameterRemappingEndpoint({
  dashboardId,
  parameterId,
  remappings,
  basePath = "/api/dashboard",
}: {
  dashboardId: DashboardId;
  parameterId: ParameterId;
  remappings: FieldValue[];
} & DashboardParameterBasePathOpts) {
  fetchMock.get(
    `path:${basePath}/${dashboardId}/params/${parameterId}/remapping`,
    ({ url }) => {
      const value = new URL(url).searchParams.get("value");
      return (
        remappings.find(
          ([remappedValue]) => String(remappedValue) === value,
        ) ?? [value]
      );
    },
  );
}
