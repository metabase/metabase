/* eslint-disable metabase/no-literal-metabase-strings -- the server's header names, in fetch mocks only */

import fetchMock from "fetch-mock";

import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { Api } from "metabase/api";

// The data app schema's entries for HTTP actions, as the schema generator writes them.
export const LINEAR_PROJECTS = {
  type: "http-action",
  entityId: "linearProjects0000001",
  name: "linearProjects",
  parameters: {
    first: { type: "integer", jsType: "number", required: true },
    after: { type: "string", jsType: "string" },
  },
  result: {
    end_cursor: { type: "string", jsType: "string" },
    has_next_page: { type: "boolean", jsType: "boolean" },
    status: { type: "enum", jsType: "string", values: ["active", "done"] },
  },
  cache: { ttlSeconds: 300 },
} as const;

export const REQUEST_DISCOUNT = {
  type: "http-action",
  entityId: "requestDiscount000001",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
    note: { type: "string", jsType: "string" },
  },
  result: {
    status: { type: "enum", jsType: "string", values: ["pending", "granted"] },
  },
} as const;

export const TAG_ISSUES = {
  type: "http-action",
  entityId: "tagIssues000000000001",
  name: "tagIssues",
  parameters: {
    ids: {
      type: "list",
      items: { type: "integer", jsType: "number" },
      required: true,
    },
    kinds: {
      type: "list",
      items: { type: "enum", jsType: "string", values: ["bug", "task"] },
    },
    priority: { type: "enum", jsType: "string", values: ["low", "high"] },
    title: { type: "string", jsType: "string" },
  },
  result: {},
} as const;

export const LINEAR_PROJECTS_EXECUTE_PATH = `path:/api/action/${LINEAR_PROJECTS.entityId}/execute`;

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

export function getRequestBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(LINEAR_PROJECTS_EXECUTE_PATH)
    .map((call) => JSON.parse(String(call.options.body)));
}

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
