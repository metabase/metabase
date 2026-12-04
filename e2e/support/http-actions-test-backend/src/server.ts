import {
  type IncomingMessage,
  type ServerResponse,
  createServer,
} from "node:http";
import type { AddressInfo } from "node:net";

import { type Config, configFromEnv } from "./config.ts";
import {
  ANY_METHOD,
  type Context,
  type Reply,
  type Route,
  decodePathSegment,
  errorReply,
  json,
  parseBody,
  queryValues,
} from "./http.ts";
import { verifyIdentity } from "./identity.ts";
import { crmRoutes } from "./routes/crm.ts";
import { echoRoutes } from "./routes/echo.ts";
import { githubRoutes } from "./routes/github.ts";
import { identityRoutes } from "./routes/identity.ts";
import { scenarioRoutes } from "./routes/scenarios.ts";
import { type State, createState, logRequest } from "./state.ts";

const MAX_REQUEST_BODY_BYTES = 5 * 1024 * 1024;

const ROUTES: Route[] = [
  ...crmRoutes,
  ...identityRoutes,
  ...githubRoutes,
  ...scenarioRoutes,
  ...echoRoutes,
];

export type RunningServer = {
  url: string;
  state: State;
  close: () => Promise<void>;
};

class BodyTooLargeError extends Error {}

async function readBody(req: IncomingMessage): Promise<Buffer> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req) {
    const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    size += buffer.length;
    if (size > MAX_REQUEST_BODY_BYTES) {
      throw new BodyTooLargeError();
    }
    chunks.push(buffer);
  }
  return Buffer.concat(chunks);
}

function internalReply(
  req: IncomingMessage,
  url: URL,
  state: State,
): Reply | undefined {
  if (url.pathname === "/__health") {
    return json(200, { ok: true });
  }
  if (url.pathname !== "/__requests") {
    return undefined;
  }
  if (req.method === "DELETE") {
    state.requests.length = 0;
    return { status: 204 };
  }
  const limit = Number(url.searchParams.get("limit") ?? state.requests.length);
  return json(200, state.requests.slice(-Math.max(0, limit)));
}

async function routeReply(ctx: Omit<Context, "params">): Promise<Reply> {
  const pathMatches = ROUTES.flatMap((route) => {
    const match = route.path.exec(ctx.url.pathname);
    return match === null ? [] : [{ route, match }];
  });
  const found = pathMatches.find(
    ({ route }) =>
      route.method === ANY_METHOD || route.method === ctx.req.method,
  );
  if (found === undefined) {
    return pathMatches.length === 0
      ? errorReply(404, `No test route for ${ctx.url.pathname}.`)
      : errorReply(
          405,
          `${ctx.req.method} isn't allowed on ${ctx.url.pathname}.`,
        );
  }
  const params = Object.fromEntries(
    Object.entries(found.match.groups ?? {}).map(([key, value]) => [
      key,
      decodePathSegment(value),
    ]),
  );
  return found.route.handle({ ...ctx, params });
}

function send(res: ServerResponse, reply: Reply): void {
  res.writeHead(reply.status, reply.headers);
  res.end(reply.body);
}

async function handleRequest(
  req: IncomingMessage,
  res: ServerResponse,
  config: Config,
  state: State,
): Promise<void> {
  const url = new URL(
    req.url ?? "/",
    `http://${req.headers.host ?? "localhost"}`,
  );
  const internal = internalReply(req, url, state);
  if (internal !== undefined) {
    send(res, internal);
    return;
  }

  const aborted = new AbortController();
  res.on("close", () => {
    if (!res.writableFinished) {
      aborted.abort();
    }
  });

  let rawBody: Buffer = Buffer.alloc(0);
  let reply: Reply;
  const identity = verifyIdentity(req, config);
  try {
    rawBody = await readBody(req);
    reply = await routeReply({
      req,
      url,
      rawBody,
      body: parseBody(req.headers["content-type"], rawBody),
      identity,
      config,
      state,
      signal: aborted.signal,
    });
  } catch (error) {
    if (aborted.signal.aborted) {
      return;
    }
    reply =
      error instanceof BodyTooLargeError
        ? errorReply(
            413,
            `The request body is over ${MAX_REQUEST_BODY_BYTES} bytes.`,
          )
        : errorReply(
            500,
            error instanceof Error ? error.message : String(error),
          );
  }

  send(res, reply);
  logRequest(
    state,
    {
      method: req.method ?? "",
      path: url.pathname,
      query: queryValues(url.searchParams),
      headers: req.headers,
      identity,
      status: reply.status,
    },
    rawBody,
  );
}

export function startServer(config: Config): Promise<RunningServer> {
  const state = createState();
  const server = createServer((req, res) => {
    handleRequest(req, res, config, state).catch((error: unknown) => {
      if (!res.headersSent) {
        send(res, errorReply(500, String(error)));
      }
    });
  });

  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(config.port, config.host, () => {
      // A server listening on a host and port has an AddressInfo, not a pipe name.
      const { port } = server.address() as AddressInfo;
      resolve({
        url: `http://${config.host}:${port}`,
        state,
        close: () =>
          new Promise((resolveClose) => {
            server.closeAllConnections();
            server.close(() => resolveClose());
          }),
      });
    });
  });
}

if (process.argv[1] === import.meta.filename) {
  const running = await startServer(configFromEnv(process.env));
  console.log(`Metabase HTTP actions test backend on ${running.url}`);
  for (const signal of ["SIGINT", "SIGTERM"] as const) {
    process.once(signal, () => {
      running.close().then(() => process.exit(0));
    });
  }
}
