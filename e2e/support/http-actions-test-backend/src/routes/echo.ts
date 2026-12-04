import {
  ANY_METHOD,
  type Context,
  type Reply,
  type Route,
  decodePathSegment,
  json,
  queryValues,
} from "../http.ts";

function echo(ctx: Context): Reply {
  return json(200, {
    method: ctx.req.method,
    path: decodePathSegment(ctx.url.pathname),
    rawPath: ctx.url.pathname,
    query: queryValues(ctx.url.searchParams),
    rawQuery: ctx.url.search,
    headers: ctx.req.headers,
    contentType: ctx.req.headers["content-type"] ?? null,
    contentLength: ctx.req.headers["content-length"] ?? null,
    bodyKind: ctx.body.kind,
    body: "value" in ctx.body ? ctx.body.value : null,
    rawBody: ctx.rawBody.toString("utf8"),
    identity: ctx.identity,
  });
}

export const echoRoutes: Route[] = [
  { method: ANY_METHOD, path: /^\/echo(?:\/.*)?$/, handle: echo },
];
