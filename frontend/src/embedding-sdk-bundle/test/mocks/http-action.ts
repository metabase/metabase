/* eslint-disable metabase/no-literal-metabase-strings -- the server's header names, in fetch mocks only */

import fetchMock from "fetch-mock";

import { getRouteRequestBodies } from "__support__/server-mocks";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { Api } from "metabase/api";

// HTTP action definitions, as a Data actions folder's `metabase.http-actions.ts` holds them.
export const LINEAR_PROJECTS = {
  entity_id: "linearProjects0000001",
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
} as const;

export const REQUEST_DISCOUNT = {
  entity_id: "requestDiscount000001",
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
} as const;

export const TAG_ISSUES = {
  entity_id: "tagIssues000000000001",
  name: "tagIssues",
  type: "http_action",
  http_action: {
    service: "crmService00000000001",
    parameters: [
      { slug: "ids", type: "list", items: { type: "integer" }, required: true },
      {
        slug: "kinds",
        type: "list",
        items: { type: "enum", values: ["bug", "task"] },
      },
      { slug: "priority", type: "enum", values: ["low", "high"] },
      { slug: "title", type: "string" },
    ],
    request: { method: "PUT", path: "/issues/tags" },
  },
} as const;

export const LINEAR_PROJECTS_EXECUTE_PATH = `path:/api/action/${LINEAR_PROJECTS.entity_id}/execute`;

export const RUN_PATH = "path:/api/ee/http-action/run";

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
