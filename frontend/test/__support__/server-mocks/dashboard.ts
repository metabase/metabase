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

export function setupDashboardByEntityIdEndpoint(dashboard: Dashboard) {
  fetchMock.get(`path:/api/dashboard/${dashboard.entity_id}`, dashboard);
}

export function setupDashboardByEntityIdNotFoundEndpoint(dashboard: Dashboard) {
  fetchMock.get(`path:/api/dashboard/${dashboard.entity_id}`, 404);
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
export function setupDashboardParameterValuesEndpoint({
  dashboardId,
  parameterId,
  parameterValues,
}: {
  dashboardId: DashboardId;
  parameterId?: ParameterId;
  parameterValues: ParameterValues;
}) {
  fetchMock.get(
    parameterId != null
      ? `path:/api/dashboard/${dashboardId}/params/${parameterId}/values`
      : `express:/api/dashboard/${dashboardId}/params/:parameterId/values`,
    parameterValues,
  );
}

/**
 * Like the real API, returns the values that contain the search query, ignoring case.
 * Without `parameterId`, answers for every parameter of the dashboard.
 */
export function setupDashboardParameterSearchEndpoint({
  dashboardId,
  parameterId,
  parameterValues,
}: {
  dashboardId: DashboardId;
  parameterId?: ParameterId;
  parameterValues: ParameterValues;
}) {
  fetchMock.get(
    parameterId != null
      ? `begin:http://localhost/api/dashboard/${dashboardId}/params/${parameterId}/search/`
      : `express:/api/dashboard/${dashboardId}/params/:parameterId/search/:query`,
    ({ url }) => {
      const query = decodeURIComponent(
        new URL(url).pathname.split("/").pop() ?? "",
      ).toLowerCase();
      return {
        ...parameterValues,
        values: parameterValues.values.filter(([value]) =>
          String(value).toLowerCase().includes(query),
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
}: {
  dashboardId: DashboardId;
  parameterId: ParameterId;
  remappings: FieldValue[];
}) {
  fetchMock.get(
    `path:/api/dashboard/${dashboardId}/params/${parameterId}/remapping`,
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
