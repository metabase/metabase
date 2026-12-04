import type { QueryValues, Reply } from "./http.ts";
import type { IdentityResult } from "./identity.ts";

const REQUEST_LOG_LIMIT = 500;
const LOGGED_BODY_LIMIT = 64 * 1024;

export type LoggedRequest = {
  id: number;
  at: string;
  method: string;
  path: string;
  query: QueryValues;
  headers: Record<string, string | string[] | undefined>;
  body: string;
  bodyTruncated: boolean;
  identity: IdentityResult;
  status: number;
};

export type State = {
  discountCount: number;
  repliesByIdempotencyKey: Map<string, Reply>;
  issueCountByRepo: Map<string, number>;
  requests: LoggedRequest[];
  requestCount: number;
};

export const createState = (): State => ({
  discountCount: 0,
  repliesByIdempotencyKey: new Map(),
  issueCountByRepo: new Map(),
  requests: [],
  requestCount: 0,
});

export function logRequest(
  state: State,
  entry: Omit<LoggedRequest, "id" | "at" | "body" | "bodyTruncated">,
  rawBody: Buffer,
): void {
  state.requestCount += 1;
  state.requests.push({
    ...entry,
    id: state.requestCount,
    at: new Date().toISOString(),
    body: rawBody.subarray(0, LOGGED_BODY_LIMIT).toString("utf8"),
    bodyTruncated: rawBody.length > LOGGED_BODY_LIMIT,
  });
  if (state.requests.length > REQUEST_LOG_LIMIT) {
    state.requests.splice(0, state.requests.length - REQUEST_LOG_LIMIT);
  }
}
