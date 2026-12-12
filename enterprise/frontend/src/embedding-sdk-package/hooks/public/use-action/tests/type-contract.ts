// --------
// Compile-time contracts of HTTP action definitions and `useDataAppAction`.
//
// Enforced by the TypeScript compiler: an `@ts-expect-error` fails the check when its line compiles.
// These fixtures never run.
// --------

// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the test fixtures the specs share
import { TAG_ISSUES } from "embedding-sdk-bundle/test/mocks/http-action";

import { defineHttpAction } from "../define-http-action";
import type { HttpActionParameters, HttpActionResult } from "../types";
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

export const listTasks = defineHttpAction({
  entity_id: "listTasks000000000001",
  name: "listTasks",
  type: "http_action",
  http_action: {
    service: "tasksService000000001",
    parameters: [
      {
        slug: "status",
        type: "enum",
        values: ["open", "done"],
        required: true,
      },
      { slug: "ids", type: "list", items: { type: "integer" } },
      {
        slug: "include_archived",
        type: "boolean",
        hidden: true,
        default: false,
      },
    ],
    request: { method: "GET", path: "/tasks" },
  },
});

export type GithubLatestReleaseParameters = Expect<
  Equal<
    HttpActionParameters<typeof GITHUB_LATEST_RELEASE>,
    { owner?: string; repo?: string }
  >
>;

export type ListTasksParameters = Expect<
  Equal<
    HttpActionParameters<typeof listTasks>,
    { status: "open" | "done"; ids?: readonly number[] }
  >
>;

export type GithubLatestReleaseResult = Expect<
  Equal<
    HttpActionResult<typeof GITHUB_LATEST_RELEASE>,
    { tag_name?: string; data?: unknown }
  >
>;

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
  // @ts-expect-error a definition has no `collection_id`: the folder of its file decides it
  collection_id: "dataActions0000000001",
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

function TypeContract() {
  const { execute, result } = useDataAppAction(EVERY_TYPE);
  // @ts-expect-error the server answers whether the viewer can run it
  void useDataAppAction(EVERY_TYPE).canExecute;

  void execute({ deal_id: 1, priority: "high" });
  void execute(
    {
      title: "Renewal",
      deal_id: 1,
      discount_pct: 12.5,
      urgent: true,
      due_on: "2026-12-02",
      due_at: "2026-12-02T10:00:00Z",
      priority: "low",
    },
    { requestId: "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed" },
  );
  // @ts-expect-error `deal_id` is required
  void execute({ priority: "high" });
  // @ts-expect-error an `integer` parameter is a number
  void execute({ deal_id: "1", priority: "high" });
  // @ts-expect-error an `enum` parameter is one of its values
  void execute({ deal_id: 1, priority: "urgent" });
  // @ts-expect-error a key is a parameter's slug
  void execute({ deal_id: 1, priority: "high", origin: "app" });
  // @ts-expect-error a hidden parameter's value is fixed
  void execute({ deal_id: 1, priority: "high", source: "app" });
  // @ts-expect-error a request id is a string
  void execute({ deal_id: 1, priority: "high" }, { requestId: 1 });

  const requestId: string | undefined = result?.request_id;
  const count: number | undefined = result?.count;
  const ratio: number | undefined = result?.ratio;
  const approved: boolean | undefined = result?.approved;
  const status: "approved" | "pending" | undefined = result?.status;
  // @ts-expect-error a `string` field is not a number
  const requestIdAsNumber: number | undefined = result?.request_id;
  // @ts-expect-error a `json` field is unknown
  const payload: string | undefined = result?.payload;
  // @ts-expect-error a field the upstream didn't send is left out
  const presentRatio: number | null = result && result.ratio;
  // @ts-expect-error the result has only the declared fields
  void result?.missing;

  return [
    requestId,
    count,
    ratio,
    approved,
    status,
    requestIdAsNumber,
    payload,
    presentRatio,
  ];
}

function SdkTypeContract() {
  // @ts-expect-error only a data app runs an HTTP action
  return useAction(EVERY_TYPE);
}

function ListTypeContract() {
  const { execute } = useDataAppAction(TAG_ISSUES);
  const kinds = ["bug"] as const;

  void execute({ ids: [1, 2], kinds: ["bug"] });
  void execute({ ids: [], kinds });
  // @ts-expect-error a list of integers holds numbers
  void execute({ ids: [1, "x"] });
  // @ts-expect-error a list parameter is a list, not a single value
  void execute({ ids: 1 });
  // @ts-expect-error a list of enum values holds only those values
  void execute({ ids: [1], kinds: ["story"] });
  // @ts-expect-error `ids` is required
  void execute({ kinds: ["bug"] });
}

void TypeContract;
void SdkTypeContract;
void ListTypeContract;
