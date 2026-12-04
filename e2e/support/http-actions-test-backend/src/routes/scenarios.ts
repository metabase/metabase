import { setTimeout as sleep } from "node:timers/promises";

import {
  ANY_METHOD,
  type Context,
  type Reply,
  type Route,
  errorReply,
  json,
  text,
} from "../http.ts";

const MAX_SLOW_MS = 120_000;
const DEFAULT_LARGE_BYTES = 2 * 1024 * 1024;
const MAX_LARGE_BYTES = 50 * 1024 * 1024;
const NO_BODY_STATUSES = new Set([204, 304]);

function integerParam(
  ctx: Context,
  name: string,
  fallback: number,
  max: number,
): number {
  const value = Number(ctx.url.searchParams.get(name) ?? fallback);
  return Number.isInteger(value) && value >= 0
    ? Math.min(value, max)
    : fallback;
}

function status(ctx: Context): Reply {
  const code = Number(ctx.params.code);
  if (!Number.isInteger(code) || code < 200 || code > 599) {
    return errorReply(400, "The status must be an integer from 200 to 599.");
  }
  return NO_BODY_STATUSES.has(code)
    ? { status: code }
    : json(code, { error: { message: `Scenario status ${code}` } });
}

async function slow(ctx: Context): Promise<Reply> {
  const ms = integerParam(ctx, "ms", 1000, MAX_SLOW_MS);
  await sleep(ms, undefined, { signal: ctx.signal });
  return json(200, { waited_ms: ms });
}

function large(ctx: Context): Reply {
  const bytes = integerParam(
    ctx,
    "bytes",
    DEFAULT_LARGE_BYTES,
    MAX_LARGE_BYTES,
  );
  return json(200, { data: "x".repeat(bytes) });
}

function redirect(ctx: Context): Reply {
  const target =
    ctx.url.searchParams.get("to") ?? "http://redirect-target.invalid/landed";
  return { status: 302, headers: { location: target } };
}

function echoSecret(ctx: Context): Reply {
  return errorReply(
    400,
    `Rejected credentials: ${ctx.req.headers.authorization ?? "(none)"}`,
  );
}

export const scenarioRoutes: Route[] = [
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/status\/(?<code>[^/]+)$/,
    handle: status,
  },
  { method: ANY_METHOD, path: /^\/scenarios\/slow$/, handle: slow },
  { method: ANY_METHOD, path: /^\/scenarios\/large$/, handle: large },
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/text-error$/,
    handle: () => text(400, "Plain text error from the test backend"),
  },
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/not-json$/,
    handle: () =>
      text(
        200,
        "<!doctype html><html><body>Not JSON</body></html>",
        "text/html; charset=utf-8",
      ),
  },
  { method: ANY_METHOD, path: /^\/scenarios\/redirect$/, handle: redirect },
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/echo-secret$/,
    handle: echoSecret,
  },
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/nested-error$/,
    handle: () =>
      json(422, {
        errors: [
          { text: "First nested error" },
          { text: "Second nested error" },
        ],
        error: { "detail.text": "Dotted key error" },
      }),
  },
  {
    method: ANY_METHOD,
    path: /^\/scenarios\/success-shapes$/,
    handle: () =>
      json(200, {
        id: "res_1",
        data: { items: [{ name: "first" }, { name: "second" }] },
        "dotted.key": "dotted value",
      }),
  },
];
