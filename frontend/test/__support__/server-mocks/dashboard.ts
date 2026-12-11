import fetchMock from "fetch-mock";

import { getNextId } from "__support__/utils";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type {
  Card,
  Dashboard,
  DashboardCard,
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

import type { MockResponse } from "./types";
import { getRouteRequestBodies, parseObjectRequestBody } from "./util";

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

/**
 * Answers `GET /api/dashboard/:id` with `response`. A function builds the
 * answer for each request.
 */
export function setupGetDashboardEndpoint(
  dashboardId: DashboardId,
  response: MockResponse<Dashboard>,
) {
  fetchMock.get(`path:/api/dashboard/${dashboardId}`, response);
}

/**
 * Answers `PUT /api/dashboard/:id` with the dashboard that `buildDashboard`
 * builds from the request body. It does not change what GET returns.
 */
export function setupUpdateDashboardEndpoint(
  dashboardId: DashboardId,
  buildDashboard: (body: Record<string, unknown>) => Dashboard,
) {
  fetchMock.put(`path:/api/dashboard/${dashboardId}`, (call) =>
    buildDashboard(parseObjectRequestBody(call)),
  );
}

/**
 * Answers `PUT /api/dashboard/:id` with an error.
 */
export function setupUpdateDashboardEndpointWithError(
  dashboardId: DashboardId,
  { status = 500, body = {} }: { status?: number; body?: object } = {},
) {
  fetchMock.put(`path:/api/dashboard/${dashboardId}`, { status, body });
}

/**
 * Answers `POST /api/dashboard/:id/copy` with `copy`.
 */
export function setupCopyDashboardEndpoint(
  dashboardId: DashboardId,
  copy: Dashboard,
) {
  fetchMock.post(`path:/api/dashboard/${dashboardId}/copy`, copy);
}

export type DashboardStoreOpts = {
  /**
   * With `cards`, PUT also stores the dashcards of the request: it drops the
   * stored dashcards that the request does not list, and gives a question
   * dashcard the card from `cards` that the request names.
   */
  cards?: Card[];
  /**
   * Builds the dashboard that PUT stores from the stored dashboard and the
   * request body. It replaces the default merge. When it returns `null`, PUT
   * answers with 400 and the store does not change.
   */
  updateDashboard?: (
    storedDashboard: Dashboard,
    body: Record<string, unknown>,
  ) => Dashboard | null;
  /**
   * Builds the dashboard that GET and PUT answer with from the stored
   * dashboard, such as one with values that other requests change. By
   * default, they answer with the stored dashboard.
   */
  serveDashboard?: (storedDashboard: Dashboard) => Dashboard;
};

/**
 * Serves the dashboard from a store that only the PUT handler changes, the way
 * the backend stores an update: PUT merges the request body into the
 * dashboard. Without `cards`, the stored dashcards stay as they are, because
 * the request does not hydrate their cards.
 *
 * Register it before `setupDashboardEndpoints`: fetch-mock answers with the
 * first route that matches.
 */
export function setupDashboardStoreEndpoints(
  dashboard: Dashboard,
  {
    cards,
    updateDashboard,
    serveDashboard = (storedDashboard) => storedDashboard,
  }: DashboardStoreOpts = {},
) {
  let storedDashboard = dashboard;
  const mergeDashboard = (
    current: Dashboard,
    fields: Record<string | number | symbol, unknown>,
  ) => {
    const dashcards =
      cards != null && Array.isArray(fields.dashcards)
        ? updateStoredDashcards({
            storedDashcards: current.dashcards,
            requestedDashcards: fields.dashcards,
            cards,
          })
        : current.dashcards;
    return Object.assign({}, current, fields, { dashcards });
  };
  const updateRouteName = `dashboard-store-${dashboard.id}-put`;
  fetchMock.get(
    `path:/api/dashboard/${dashboard.id}`,
    () => serveDashboard(storedDashboard),
    { name: `dashboard-store-${dashboard.id}-get` },
  );
  fetchMock.put(
    `path:/api/dashboard/${dashboard.id}`,
    (call) => {
      const fields = parseObjectRequestBody(call);
      const updatedDashboard =
        updateDashboard != null
          ? updateDashboard(storedDashboard, fields)
          : mergeDashboard(storedDashboard, fields);
      if (updatedDashboard == null) {
        return { status: 400, body: {} };
      }
      storedDashboard = updatedDashboard;
      return serveDashboard(storedDashboard);
    },
    { name: updateRouteName },
  );

  return {
    /** The dashboard as the store keeps it now. */
    getDashboard: () => storedDashboard,
    /** The PUT bodies, in the order they arrived. */
    getUpdateRequests: () => getRouteRequestBodies(updateRouteName),
  };
}

function updateStoredDashcards({
  storedDashcards,
  requestedDashcards,
  cards,
}: {
  storedDashcards: DashboardCard[];
  requestedDashcards: unknown[];
  cards: Card[];
}): DashboardCard[] {
  const requestedCardIds = new Map(
    requestedDashcards
      .filter(isObject)
      .map((dashcard) => [dashcard.id, dashcard.card_id]),
  );
  return storedDashcards
    .filter((dashcard) => requestedCardIds.has(dashcard.id))
    .map((dashcard) => {
      const card = cards.find(
        ({ id }) => id === requestedCardIds.get(dashcard.id),
      );
      return card != null && isQuestionDashCard(dashcard)
        ? { ...dashcard, card_id: card.id, card }
        : dashcard;
    });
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
  metadata: MockResponse<DashboardQueryMetadata>,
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
  delay,
}: {
  dashboardId: DashboardId;
  parameterId?: ParameterId;
  parameterValues: ParameterValues;
  delay?: number;
} & DashboardParameterBasePathOpts) {
  fetchMock.get(
    parameterId != null
      ? `path:${basePath}/${dashboardId}/params/${parameterId}/values`
      : `express:${basePath}/${dashboardId}/params/:parameterId/values`,
    parameterValues,
    { delay },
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
