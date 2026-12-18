import fetchMock from "fetch-mock";

import type {
  ActionTestResult,
  CardId,
  DashCardId,
  DashboardId,
  DataActionListItem,
  GetPublicAction,
  HttpAction,
  ParametersForActionExecution,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";
import {
  createMockImplicitQueryAction,
  createMockQueryAction,
} from "metabase-types/api/mocks";
import { isHttpAction } from "metabase-types/guards";

export function setupActionEndpoints(action: WritebackAction) {
  const getName = `action-${action.id}-get`;
  const putName = `action-${action.id}-put`;

  fetchMock.get(`path:/api/action/${action.id}`, action, { name: getName });
  fetchMock.put(`path:/api/action/${action.id}`, action, { name: putName });
  fetchMock.delete(`path:/api/action/${action.id}`, action);
}

export function setupGetActionEndpointError(
  actionId: WritebackActionId,
  status: number,
  body: string,
) {
  fetchMock.get(`path:/api/action/${actionId}`, { status, body });
}

function setupActionPostEndpoint() {
  fetchMock.post(
    "path:/api/action",
    async (call) => {
      const data = await call?.request?.json();
      if (data.type === "implicit") {
        return createMockImplicitQueryAction(data);
      }
      if (data.type === "query") {
        return createMockQueryAction(data);
      }
      throw new Error(`Unknown action type: ${data.type}`);
    },
    { name: "action-post" },
  );
}

export function setupActionByEntityIdEndpoint(action: WritebackAction) {
  fetchMock.get(`path:/api/action/${action.entity_id}`, action);
}

/** The list answers every action it's given, HTTP actions included, as `include-http` makes it for a superuser. */
export function setupActionsEndpoints(actions: DataActionListItem[]) {
  fetchMock.get("path:/api/action", actions);

  setupActionPostEndpoint();

  actions.forEach((action) => {
    if (!isHttpAction(action)) {
      setupActionEndpoints(action);
    }
  });
}

/**
 * The list answers the HTTP type and one `archived` state per call, as the backend does, and
 * `POST /api/ee/http-action/:id/cache/invalidate` sets the action's `cache_invalidated_at` to now; the list and
 * `GET /api/action/:id` then serve the stored actions.
 */
export function setupHttpActionsEndpoints(initialActions: HttpAction[]) {
  let actions = initialActions;
  const findAction = (id: WritebackActionId) =>
    actions.find((action) => action.id === id);
  fetchMock.get("path:/api/action", ({ url }) => {
    const params = new URL(url).searchParams;
    const archived = params.get("archived") === "true";
    return actions.filter(
      (action) =>
        action.type === params.get("type") && action.archived === archived,
    );
  });

  initialActions.forEach(({ id }) => {
    fetchMock.get(`path:/api/action/${id}`, () => findAction(id));
    fetchMock.post(
      `path:/api/ee/http-action/${id}/cache/invalidate`,
      () => {
        const update = { cache_invalidated_at: new Date().toISOString() };
        actions = actions.map((action) =>
          action.id === id ? { ...action, ...update } : action,
        );
        return update;
      },
      { name: `http-action-${id}-cache-invalidate` },
    );
  });
}

type TestActionRefusal = {
  status: number;
  body: { message: string; "error-code": string };
};

/**
 * `POST /api/ee/http-action/test` answers with a test run, or with the error status and body of a test it refuses.
 */
export function setupTestActionEndpoint(
  response: ActionTestResult | TestActionRefusal,
) {
  fetchMock.post("path:/api/ee/http-action/test", response, {
    name: "action-test",
  });
}

export function setupModelActionsEndpoints(
  actions: WritebackAction[],
  modelId: CardId,
) {
  fetchMock.get({
    url: "path:/api/action",
    query: { "model-id": modelId },
    response: actions,
    name: `model-${modelId}-actions-list`,
  });

  setupActionPostEndpoint();

  actions.forEach((action) => setupActionEndpoints(action));
}

export function setupListPublicActionsEndpoint(
  publicActions: GetPublicAction[],
) {
  fetchMock.get("path:/api/action/public", publicActions);
}

export function setupPrefetchActionValuesEndpoint(
  actionId: WritebackActionId,
  values: ParametersForActionExecution,
) {
  fetchMock.post(`path:/api/action/${actionId}/execute/values`, values);
}

export function setupPrefetchDashcardValuesEndpoint(
  dashboardId: DashboardId,
  dashcardId: DashCardId,
  values: ParametersForActionExecution,
) {
  fetchMock.post(
    `path:/api/dashboard/${dashboardId}/dashcard/${dashcardId}/execute/values`,
    values,
  );
}

export function setupExecuteActionEndpoint(
  actionId: WritebackActionId,
  { status = 200, body = {} }: { status?: number; body?: object } = {},
) {
  fetchMock.post(
    `path:/api/action/${actionId}/execute`,
    { status, body },
    { name: `action-${actionId}-execute` },
  );
}
