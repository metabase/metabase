import type { IncomingMessage } from "node:http";

import type { Config } from "./config.ts";
import type { IdentityResult } from "./identity.ts";
import type { State } from "./state.ts";

export type Reply = {
  status: number;
  headers?: Record<string, string>;
  body?: string | Buffer;
};

export type Context = {
  req: IncomingMessage;
  url: URL;
  params: Record<string, string>;
  rawBody: Buffer;
  body: ParsedBody;
  identity: IdentityResult;
  config: Config;
  state: State;
  signal: AbortSignal;
};

export type Route = {
  method: string;
  path: RegExp;
  handle: (ctx: Context) => Reply | Promise<Reply>;
};

export type QueryValues = Record<string, string | string[]>;

export type ParsedBody =
  | { kind: "none" }
  | { kind: "json"; value: unknown }
  | { kind: "invalid-json"; text: string }
  | { kind: "form"; value: QueryValues }
  | { kind: "text"; value: string };

export const ANY_METHOD = "*";

export const json = (
  status: number,
  value: unknown,
  headers: Record<string, string> = {},
): Reply => ({
  status,
  headers: { "content-type": "application/json; charset=utf-8", ...headers },
  body: JSON.stringify(value),
});

export const text = (
  status: number,
  value: string,
  contentType = "text/plain; charset=utf-8",
): Reply => ({ status, headers: { "content-type": contentType }, body: value });

export const errorReply = (status: number, message: string): Reply =>
  json(status, { error: { message } });

export const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);

export function mediaType(contentType: string | undefined): string | undefined {
  const type = contentType?.split(";")[0]?.trim().toLowerCase();
  return type === "" ? undefined : type;
}

export function queryValues(params: URLSearchParams): QueryValues {
  const values: QueryValues = {};
  for (const key of new Set(params.keys())) {
    const all = params.getAll(key);
    values[key] = all.length === 1 && all[0] !== undefined ? all[0] : all;
  }
  return values;
}

export function parseBody(
  contentType: string | undefined,
  raw: Buffer,
): ParsedBody {
  if (raw.length === 0) {
    return { kind: "none" };
  }
  const rawText = raw.toString("utf8");
  const type = mediaType(contentType);
  if (type === "application/json" || type?.endsWith("+json")) {
    try {
      return { kind: "json", value: JSON.parse(rawText) };
    } catch {
      return { kind: "invalid-json", text: rawText };
    }
  }
  if (type === "application/x-www-form-urlencoded") {
    return { kind: "form", value: queryValues(new URLSearchParams(rawText)) };
  }
  return { kind: "text", value: rawText };
}

export function bearerToken(req: IncomingMessage): string | undefined {
  const header = req.headers.authorization;
  return header?.startsWith("Bearer ")
    ? header.slice("Bearer ".length)
    : undefined;
}

export function decodePathSegment(segment: string): string {
  try {
    return decodeURIComponent(segment);
  } catch {
    return segment;
  }
}
