// --------
// Compile-time contracts of HTTP action declarations, `useDataAppAction` and the read hooks.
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

export const githubLatestRelease = defineHttpAction({
  entityId: "githubLatestRelease01",
  parameters: {
    owner: { type: "string", required: true },
    repo: { type: "string", required: true },
  },
  result: { tag_name: "string", data: "json" },
});

// @ts-expect-error a declaration holds the action's entity id
defineHttpAction({ parameters: {} });

defineHttpAction({
  entityId: "githubLatestRelease01",
  // @ts-expect-error a parameter's type is one the server knows
  parameters: { owner: { type: "text" } },
});

defineHttpAction({
  entityId: "githubLatestRelease01",
  parameters: {},
  // @ts-expect-error a result field's type is one the server knows
  result: { tag_name: "text" },
});

defineHttpAction({
  entityId: "githubLatestRelease01",
  // @ts-expect-error a list's items can't be booleans: the server refuses such a list
  parameters: { flags: { type: "list", items: { type: "boolean" } } },
});

const EVERY_TYPE = defineHttpAction({
  entityId: "httpAction00000000012",
  parameters: {
    title: { type: "string" },
    deal_id: { type: "integer", required: true },
    discount_pct: { type: "number" },
    urgent: { type: "boolean" },
    due_on: { type: "date" },
    due_at: { type: "datetime" },
    priority: {
      type: "enum",
      required: true,
      values: ["low", "normal", "high"],
    },
    ids: { type: "list", items: { type: "integer" } },
    kinds: { type: "list", items: { type: "enum", values: ["bug", "task"] } },
  },
  result: {
    request_id: "string",
    count: "integer",
    ratio: "number",
    approved: "boolean",
    payload: "json",
    status: { type: "enum", values: ["approved", "pending"] },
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

function ExecuteContract() {
  const { execute, result } = useDataAppAction(EVERY_TYPE);

  void execute({ deal_id: 1, priority: "low" });
  // @ts-expect-error a parameter's value has the parameter's type
  void execute({ deal_id: "1", priority: "low" });
  // @ts-expect-error an enum takes only its values
  void execute({ deal_id: 1, priority: "urgent" });
  // @ts-expect-error a parameter the action doesn't declare is refused
  void execute({ deal_id: 1, priority: "low", unknown: 1 });

  return result?.status;
}

export type ExecuteContractStatus = Expect<
  Equal<ReturnType<typeof ExecuteContract>, "approved" | "pending" | undefined>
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
void ExecuteContract;
void useEveryTypeRead;
void useEveryTypePages;
void SdkTypeContract;
