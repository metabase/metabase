import fetchMock from "fetch-mock";

import type {
  ActionProvider,
  ActionTestResult,
  CardId,
  DashCardId,
  DashboardId,
  GetPublicAction,
  HttpAction,
  HttpActionDraft,
  ParametersForActionExecution,
  ResolveHttpActionRequest,
  ResolvedHttpAction,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";
import {
  createMockImplicitQueryAction,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { parseObjectRequestBody, parseRequestBody } from "./util";

export function setupActionEndpoints(action: WritebackAction) {
  const getName = `action-${action.id}-get`;
  const putName = `action-${action.id}-put`;

  fetchMock.get(`path:/api/action/${action.id}`, action, { name: getName });
  fetchMock.put(`path:/api/action/${action.id}`, action, { name: putName });
  fetchMock.delete(`path:/api/action/${action.id}`, action);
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

export function setupActionsEndpoints(actions: WritebackAction[]) {
  fetchMock.get("path:/api/action", actions);

  setupActionPostEndpoint();

  actions.forEach((action) => setupActionEndpoints(action));
}

/**
 * The list answers one type and `archived` state per call, as the backend does. A `PUT` merges its body into the
 * stored action, which it answers with and which the list and `GET /api/action/:id` then serve; `getActions` returns
 * the stored actions.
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
    fetchMock.put(
      `path:/api/action/${id}`,
      (call) => {
        const update = parseObjectRequestBody(call);
        actions = actions.map((action) =>
          action.id === id
            ? // the body is the partial action the endpoint's typed mutation builds
              ({ ...action, ...update } as HttpAction)
            : action,
        );
        return findAction(id);
      },
      { name: `http-action-${id}-put` },
    );
    fetchMock.delete(`path:/api/action/${id}`, 204);
  });

  return { getActions: () => actions };
}

/** `POST /api/action` answers with `action`, whatever it's sent, which `GET /api/action/:id` then serves. */
export function setupCreateHttpActionEndpoint(action: HttpAction) {
  fetchMock.post("path:/api/action", action, { name: "http-action-post" });
  fetchMock.get(`path:/api/action/${action.id}`, action);
}

/**
 * `POST /api/ee/http-action/:id/cache/invalidate` answers that the cache of the action with `actionId` was cleared at
 * `time`.
 */
export function setupInvalidateHttpActionCacheEndpoint(
  actionId: WritebackActionId,
  time: string,
) {
  fetchMock.post(
    `path:/api/ee/http-action/${actionId}/cache/invalidate`,
    { cache_invalidated_at: time },
    { name: `http-action-${actionId}-cache-invalidate` },
  );
}

export function setupActionProvidersEndpoint(
  providers: ActionProvider[],
  { delay }: { delay?: number } = {},
) {
  fetchMock.get("path:/api/ee/http-action/template", providers, { delay });
}

type ResolveHttpActionRefusal = {
  status: number;
  body: { errors?: Record<string, string>; message?: string };
};

/**
 * `POST /api/ee/http-action/resolve` answers with what `resolve` returns for the draft it's sent: a resolution, or
 * an error status and body, such as the 400 of a draft a save would refuse.
 */
export function setupResolveHttpActionEndpoint(
  resolve: (
    action: HttpActionDraft,
  ) => ResolvedHttpAction | ResolveHttpActionRefusal,
) {
  fetchMock.post(
    "path:/api/ee/http-action/resolve",
    (call) => {
      // the body is the one the endpoint's typed query builds
      const { action } = parseRequestBody(call) as ResolveHttpActionRequest;
      return resolve(action);
    },
    { name: "action-resolve" },
  );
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
