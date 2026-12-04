import { useActionQuery } from "../use-action-query";

// The data app schema's entries for HTTP actions, as the schema generator writes them.
const LINEAR_PROJECTS = {
  type: "http-action",
  entityId: "linearProjects0000001",
  name: "linearProjects",
  parameters: {
    first: { type: "integer", jsType: "number", required: true },
    after: { type: "string", jsType: "string" },
  },
  result: {
    end_cursor: { type: "string", jsType: "string" },
    status: { type: "enum", jsType: "string", values: ["active", "done"] },
  },
  cache: { ttlSeconds: 300 },
} as const;

const REQUEST_DISCOUNT = {
  type: "http-action",
  entityId: "requestDiscount000001",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
  },
  result: {},
} as const;

export function useTypedRead() {
  const { data, error, isLoading, fetchedAt, refetch } = useActionQuery(
    LINEAR_PROJECTS,
    { first: 50, after: "c-1" },
    { enabled: true },
  );

  const endCursor: string | undefined = data?.end_cursor;
  const status: "active" | "done" | undefined = data?.status;
  const errorCode: string | undefined = error?.data.errorCode;
  const retryAfter: number | undefined = error?.retryAfter;
  const loading: boolean = isLoading;
  const asOf: Date | null = fetchedAt;
  const done: Promise<void> = refetch({ fresh: true });

  // @ts-expect-error a `string` field is not a number
  const endCursorAsNumber: number | undefined = data?.end_cursor;
  // @ts-expect-error the result has only the declared fields
  void data?.missing;

  return [
    endCursor,
    status,
    errorCode,
    retryAfter,
    loading,
    asOf,
    done,
    endCursorAsNumber,
  ];
}

export function useTypedParameters() {
  // @ts-expect-error `first` is required
  useActionQuery(LINEAR_PROJECTS, { after: "c-1" });
  // @ts-expect-error an `integer` parameter is a number
  useActionQuery(LINEAR_PROJECTS, { first: "50" });
  // @ts-expect-error a key is a parameter's slug
  useActionQuery(LINEAR_PROJECTS, { first: 50, cursor: "c-1" });
}

export function useUncachedRead() {
  // @ts-expect-error a read takes only a schema entry with a cache; `useAction` runs the others
  return useActionQuery(REQUEST_DISCOUNT, { deal_id: 1 });
}
