// --------
// Compile-time contracts of HTTP action definitions, `useDataAppAction` and the read hooks.
//
// Enforced by the TypeScript compiler: an `@ts-expect-error` fails the check when its line compiles.
// These fixtures never run.
// --------

import type { UseActionInfiniteQueryOptions } from "../../use-action-infinite-query/types";
import { useActionInfiniteQuery } from "../../use-action-infinite-query/use-action-infinite-query";
import { useActionQuery } from "../../use-action-query/use-action-query";
import { defineHttpAction } from "../define-http-action";
import type {
  HttpActionParameters,
  HttpActionResult,
  UseHttpActionResult,
} from "../types";
import { useAction, useDataAppAction } from "../use-action";

// Exact, unlike assignability both ways, which takes a missing key for an optional one.
type Equal<TActual, TExpected> =
  (<T>() => T extends TActual ? 1 : 2) extends <T>() => T extends TExpected
    ? 1
    : 2
    ? true
    : false;
type Expect<T extends true> = T;

const GITHUB_LATEST_RELEASE = {
  entity_id: "githubLatestRelease01",
  name: "githubLatestRelease",
  description: "The latest release of a repository",
  type: "http_action",
  http_action: {
    service: "githubService00000001",
    parameters: [
      { slug: "owner", type: "string" },
      { slug: "repo", type: "string" },
    ],
    request: {
      method: "GET",
      path: "/repos/{{params.owner}}/{{params.repo}}/releases/latest",
    },
    response: {
      result: {
        tag_name: "string",
        data: { type: "json", path: "x" },
      },
    },
  },
} as const;

export const githubLatestRelease = defineHttpAction(GITHUB_LATEST_RELEASE);

// @ts-expect-error a definition holds the action's entity id, name and `http_action`
defineHttpAction({ type: "http_action" });

defineHttpAction({
  ...GITHUB_LATEST_RELEASE,
  // @ts-expect-error a definition's type is `http_action`
  type: "http-action",
});

defineHttpAction({
  ...GITHUB_LATEST_RELEASE,
  http_action: {
    ...GITHUB_LATEST_RELEASE.http_action,
    // @ts-expect-error a parameter's type is one the server knows
    parameters: [{ slug: "owner", type: "text" }],
  },
});

defineHttpAction({
  ...GITHUB_LATEST_RELEASE,
  // @ts-expect-error a definition has no `collection_id`: the app's collection gives it
  collection_id: "appCollection00000001",
});

defineHttpAction({
  ...GITHUB_LATEST_RELEASE,
  http_action: {
    ...GITHUB_LATEST_RELEASE.http_action,
    parameters: [
      // @ts-expect-error a parameter has only the keys of its type
      { slug: "owner", type: "string", values: ["octocat"] },
    ],
  },
});

defineHttpAction({
  ...GITHUB_LATEST_RELEASE,
  http_action: {
    ...GITHUB_LATEST_RELEASE.http_action,
    response: {
      result: { tag_name: "string" },
      // @ts-expect-error a key the server doesn't know, such as a misspelt one, is refused
      cahce: false,
    },
  },
});

const EVERY_TYPE = defineHttpAction({
  entity_id: "httpAction00000000012",
  name: "everyType",
  type: "http_action",
  http_action: {
    service: "crmService00000000001",
    parameters: [
      { slug: "title", type: "string" },
      { slug: "deal_id", type: "integer", required: true },
      { slug: "discount_pct", type: "number" },
      { slug: "urgent", type: "boolean" },
      { slug: "due_on", type: "date" },
      { slug: "due_at", type: "datetime" },
      {
        slug: "priority",
        type: "enum",
        required: true,
        values: ["low", "normal", "high"],
      },
      { slug: "ids", type: "list", items: { type: "integer" } },
      {
        slug: "kinds",
        type: "list",
        items: { type: "enum", values: ["bug", "task"] },
      },
      { slug: "source", type: "string", hidden: true, default: "app" },
    ],
    request: { method: "POST", path: "/deals/{{params.deal_id}}" },
    response: {
      result: {
        request_id: { path: "id", type: "string" },
        count: "integer",
        ratio: "number",
        approved: "boolean",
        payload: "json",
        status: { type: "enum", values: ["approved", "pending"] },
      },
    },
  },
});

export type EveryTypeParameters = Expect<
  Equal<
    HttpActionParameters<typeof EVERY_TYPE>,
    {
      title?: string;
      deal_id: number;
      discount_pct?: number;
      urgent?: boolean;
      due_on?: string;
      due_at?: string;
      priority: "low" | "normal" | "high";
      ids?: readonly number[];
      kinds?: readonly ("bug" | "task")[];
    }
  >
>;

export type EveryTypeResult = Expect<
  Equal<
    HttpActionResult<typeof EVERY_TYPE>,
    {
      request_id?: string;
      count?: number;
      ratio?: number;
      approved?: boolean;
      payload?: unknown;
      status?: "approved" | "pending";
    }
  >
>;

const useEveryType = () => useDataAppAction(EVERY_TYPE);

export type EveryTypeHook = Expect<
  Equal<ReturnType<typeof useEveryType>, UseHttpActionResult<typeof EVERY_TYPE>>
>;

const useEveryTypeRead = () =>
  useActionQuery(EVERY_TYPE, { deal_id: 1, priority: "low" });

export type EveryTypeRead = Expect<
  Equal<
    ReturnType<typeof useEveryTypeRead>["data"],
    HttpActionResult<typeof EVERY_TYPE> | null
  >
>;

const useEveryTypePages = () =>
  useActionInfiniteQuery(EVERY_TYPE, {
    params: { deal_id: 1, priority: "low" },
    getNextParams: () => null,
  });

export type EveryTypePages = Expect<
  Equal<
    ReturnType<typeof useEveryTypePages>["pages"],
    HttpActionResult<typeof EVERY_TYPE>[]
  >
>;

export type EveryTypeNextParams = Expect<
  Equal<
    UseActionInfiniteQueryOptions<typeof EVERY_TYPE>["getNextParams"],
    (
      lastPage: HttpActionResult<typeof EVERY_TYPE>,
      pages: HttpActionResult<typeof EVERY_TYPE>[],
    ) => HttpActionParameters<typeof EVERY_TYPE> | null | undefined
  >
>;

function SdkTypeContract() {
  // @ts-expect-error only a data app runs an HTTP action
  return useAction(EVERY_TYPE);
}

void useEveryType;
void useEveryTypeRead;
void useEveryTypePages;
void SdkTypeContract;
