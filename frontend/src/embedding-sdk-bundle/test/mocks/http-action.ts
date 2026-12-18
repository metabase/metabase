/* eslint-disable metabase/no-literal-metabase-strings -- the server's header names, in fetch mocks only */

import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { getRouteRequestBodies } from "__support__/server-mocks";
import { createMockApiState, seedCurrentUserApiState } from "__support__/state";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";
import { Api } from "metabase/api";
import { createMockUser } from "metabase-types/api/mocks";

// A paged HTTP action as `defineHttpAction` declares it.
export const LINEAR_PROJECTS = {
  type: "http_action",
  entityId: "linearProjects0000001",
  parameters: {
    first: { type: "integer", required: true },
    after: { type: "string" },
  },
  result: {
    end_cursor: "string",
    has_next_page: "boolean",
    status: { type: "enum", values: ["active", "done"] },
  },
} as const;

// An HTTP action as `defineHttpAction` declares it in a data app's `src/metabase.actions.ts`.
export const REQUEST_DISCOUNT = {
  type: "http_action",
  entityId: "requestDiscount000001",
  parameters: {
    deal_id: { type: "integer", required: true },
    note: { type: "string" },
  },
  result: { status: { type: "enum", values: ["pending", "granted"] } },
} as const;

// What the dev preview runs for `REQUEST_DISCOUNT`: the keys of its YAML file but its collection.
export const REQUEST_DISCOUNT_ACTION = {
  entity_id: REQUEST_DISCOUNT.entityId,
  name: "requestDiscount",
  description: "Asks the CRM for a discount on a deal",
  type: "http_action",
  http_action: {
    service: "crmService00000000001",
    parameters: [
      { slug: "deal_id", type: "integer", required: true },
      { slug: "note", type: "string", max_length: 500 },
      { slug: "source", type: "string", hidden: true, default: "app" },
    ],
    request: {
      method: "POST",
      path: "/deals/{{params.deal_id}}/discounts",
      body: {
        type: "json",
        content: { note: "{{params.note}}", source: "{{params.source}}" },
      },
    },
    response: {
      result: { status: { type: "enum", values: ["pending", "granted"] } },
    },
  },
};

// The YAML file of `REQUEST_DISCOUNT`, as the dev server serves it.
export const REQUEST_DISCOUNT_FILE = {
  ...REQUEST_DISCOUNT_ACTION,
  collection_id: "dataActionsFolder0001",
  "serdes/meta": [{ model: "Action" }],
};

export const REQUEST_DISCOUNT_FILE_PATH = `path:${DATA_APP_DEV_RESOURCE_PATH}/${REQUEST_DISCOUNT.entityId}`;

// What the dev preview runs for `LINEAR_PROJECTS`: the keys of its YAML file but its collection.
export const LINEAR_PROJECTS_ACTION = {
  entity_id: LINEAR_PROJECTS.entityId,
  name: "linearProjects",
  type: "http_action",
  http_action: {
    service: "linearService00000001",
    parameters: [
      { slug: "first", type: "integer", required: true },
      { slug: "after", type: "string" },
    ],
    request: {
      method: "POST",
      body: {
        type: "graphql",
        query:
          "query($first: Int!, $after: String) { projects(first: $first, after: $after) { pageInfo { endCursor hasNextPage } } }",
        variables: { first: "{{params.first}}", after: "{{params.after}}" },
      },
    },
    response: {
      result: {
        end_cursor: {
          path: "data.projects.pageInfo.endCursor",
          type: "string",
        },
        has_next_page: {
          path: "data.projects.pageInfo.hasNextPage",
          type: "boolean",
        },
        status: { type: "enum", values: ["active", "done"] },
      },
    },
  },
};

export const LINEAR_PROJECTS_FILE_PATH = `path:${DATA_APP_DEV_RESOURCE_PATH}/${LINEAR_PROJECTS.entityId}`;

export const TAG_ISSUES = {
  type: "http_action",
  entityId: "tagIssues000000000001",
  parameters: {
    ids: { type: "list", items: { type: "integer" }, required: true },
    kinds: { type: "list", items: { type: "enum", values: ["bug", "task"] } },
    priority: { type: "enum", values: ["low", "high"] },
    title: { type: "string" },
  },
} as const;

export const LINEAR_PROJECTS_EXECUTE_PATH = `path:/api/action/${LINEAR_PROJECTS.entityId}/execute`;

export const RUN_PATH = "path:/api/ee/http-action/run";

export type ActionStoreOpts = {
  isAdmin?: boolean;
  hasUser?: boolean;
};

/**
 * A store with the RTK Query `Api` reducer and middleware, which the action
 * functions dispatch through, and a current user, an admin with `isAdmin`,
 * unless `hasUser` is false.
 */
export function createActionStore({
  isAdmin = false,
  hasUser = true,
}: ActionStoreOpts = {}) {
  const store = getStore(
    { [Api.reducerPath]: Api.reducer },
    {
      [Api.reducerPath]: hasUser
        ? seedCurrentUserApiState(
            createMockApiState(),
            createMockUser({ is_superuser: isAdmin }),
          )
        : createMockApiState(),
    },
    [Api.middleware],
  );
  // The test store is built from the main-app `State`, so it does not carry the
  // SDK-only slices of `SdkStoreState`. The action functions only touch
  // `dispatch`, and `getState` for the current user, which are compatible.
  return store as unknown as SdkStore;
}

export type ExecuteResponse = {
  status: number;
  body: Record<string, unknown> | string;
  headers?: Record<string, string>;
};

/** The response to a read of an action that caches: `body`, `age` seconds old, kept for `ttl` seconds. */
export const cachedResult = (
  body: Record<string, unknown>,
  { age = 0, ttl = 300 }: { age?: number; ttl?: number } = {},
): ExecuteResponse => ({
  status: 200,
  body,
  headers: {
    "X-Metabase-Result-Age": String(age),
    "X-Metabase-Result-TTL": String(ttl),
  },
});

export const getRequestCount = () =>
  fetchMock.callHistory.calls(LINEAR_PROJECTS_EXECUTE_PATH).length;

export const getRequestBodies = () =>
  getRouteRequestBodies(LINEAR_PROJECTS_EXECUTE_PATH);

export const getRequestIds = (path: string) =>
  fetchMock.callHistory
    .calls(path)
    .map((call) =>
      new Headers(call.options.headers).get("x-metabase-request-id"),
    );

// A read's entry appears in the store as it starts, before its request does.
export const getReadEntries = (store: SdkStore) =>
  Object.values(store.getState()[Api.reducerPath].queries).filter(
    (entry) => entry?.endpointName?.startsWith("queryHttpAction") === true,
  );

export function respondInOrder(
  path: string,
  responses: (ExecuteResponse | Promise<ExecuteResponse>)[],
) {
  const pending = [...responses];
  fetchMock.post(path, () => {
    const response = pending.shift();
    if (response === undefined) {
      throw new Error(`No response left for ${path}`);
    }
    return response;
  });
}
