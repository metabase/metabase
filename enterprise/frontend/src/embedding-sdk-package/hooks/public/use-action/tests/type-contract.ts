// --------
// Compile-time contracts of `useDataAppAction` for HTTP actions.
//
// Enforced by the TypeScript compiler: an `@ts-expect-error` fails the check when its line compiles.
// These fixtures never run.
// --------

import { useAction, useDataAppAction } from "../use-action";

// The data app schema's entry for an HTTP action, as the schema generator writes it.
const EVERY_TYPE = {
  type: "http-action",
  entityId: "httpAction00000000012",
  name: "everyType",
  parameters: {
    title: {
      type: "string",
      jsType: "string",
    },
    deal_id: {
      type: "integer",
      jsType: "number",
      required: true,
    },
    discount_pct: {
      type: "number",
      jsType: "number",
    },
    urgent: {
      type: "boolean",
      jsType: "boolean",
    },
    due_on: {
      type: "date",
      jsType: "string",
    },
    due_at: {
      type: "datetime",
      jsType: "string",
    },
    priority: {
      type: "enum",
      jsType: "string",
      required: true,
      values: ["low", "normal", "high"],
    },
  },
  result: {
    request_id: {
      type: "string",
      jsType: "string",
    },
    count: {
      type: "integer",
      jsType: "number",
    },
    ratio: {
      type: "number",
      jsType: "number",
    },
    approved: {
      type: "boolean",
      jsType: "boolean",
    },
    payload: {
      type: "json",
      jsType: "unknown",
    },
    status: {
      type: "enum",
      jsType: "string",
      values: ["approved", "pending"],
    },
  },
} as const;

function TypeContract() {
  const { execute, result } = useDataAppAction(EVERY_TYPE);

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

const TAG_ISSUES = {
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
  },
  result: {},
} as const;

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
