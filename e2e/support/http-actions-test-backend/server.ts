import {
  type IncomingHttpHeaders,
  type IncomingMessage,
  type Server,
  createServer,
} from "node:http";
import { text } from "node:stream/consumers";

import { type JWTPayload, jwtVerify } from "jose";

const PORT = 4600;
const HOST = "127.0.0.1";
const CRM_API_TOKEN = "crm-test-token";
const TOKEN_USE = "http-action-identity";
const MAX_DEAL_ID = 999;
const MAX_ALLOWED_DISCOUNT = 50;
const MAX_SELF_APPROVED_DISCOUNT = 15;
const APPROVER_GROUP = "Finance";

/** `claims` when the X-Metabase-Identity token is valid, `reason` when it isn't. */
type Identity = {
  status: "absent" | "valid" | "invalid";
  claims?: JWTPayload;
  reason?: string;
};

export type LoggedRequest = {
  method: string;
  path: string;
  query: Record<string, string | string[]>;
  headers: IncomingHttpHeaders;
  /** The parsed JSON, or the text of a body that isn't JSON. */
  body: unknown;
  identity: Identity;
  status: number;
};

type Context = Omit<LoggedRequest, "status"> & {
  url: URL;
  params: Record<string, string>;
};
type Reply = { status: number; body: unknown };
type Deal = { id: number; name: string; amount: number; stage: string };

let server: Server | null = null;
let jwtSecret = new Uint8Array();
const requests: LoggedRequest[] = [];
let discounts = 0;

const failure = (status: number, message: string): Reply => ({
  status,
  body: { error: { message } },
});

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);

function parseBody(body: string): unknown {
  try {
    return body === "" ? undefined : JSON.parse(body);
  } catch {
    return body;
  }
}

function queryValues(params: URLSearchParams) {
  return Object.fromEntries(
    [...new Set(params.keys())].map((key) => {
      const values = params.getAll(key);
      return [key, values.length === 1 ? values[0] : values];
    }),
  );
}

async function verifyIdentity(
  req: IncomingMessage,
  url: URL,
): Promise<Identity> {
  const token = req.headers["x-metabase-identity"];
  if (typeof token !== "string") {
    return { status: "absent" };
  }
  try {
    const { payload } = await jwtVerify(token, jwtSecret, {
      algorithms: ["HS256"],
      audience: url.hostname,
      requiredClaims: ["exp"],
      maxTokenAge: "1m",
      clockTolerance: 60,
    });
    if (payload["metabase/token_use"] !== TOKEN_USE) {
      throw new Error(
        `The metabase/token_use claim must be ${TOKEN_USE}, which keeps the token from being a Metabase login.`,
      );
    }
    if (payload.htm !== req.method) {
      throw new Error(
        `The htm claim is ${String(payload.htm)}, not ${req.method}.`,
      );
    }
    // RFC 9449: htu is the target URI without its query and fragment.
    const htu = URL.parse(String(payload.htu));
    if (
      htu === null ||
      htu.search !== "" ||
      htu.hash !== "" ||
      htu.host !== url.host ||
      htu.pathname !== url.pathname
    ) {
      throw new Error(
        `The htu claim is ${String(payload.htu)}, not this request's URL.`,
      );
    }
    return { status: "valid", claims: payload };
  } catch (error) {
    return {
      status: "invalid",
      reason: error instanceof Error ? error.message : String(error),
    };
  }
}

/** Checks the CRM's token, the caller's identity and the deal, before `handle` answers. */
const crm =
  (handle: (ctx: Context, deal: Deal) => Reply) =>
  (ctx: Context): Reply => {
    const id = Number(ctx.params.dealId);
    if (ctx.headers.authorization !== `Bearer ${CRM_API_TOKEN}`) {
      return failure(401, "The CRM API token is missing or wrong.");
    }
    if (ctx.identity.status === "invalid") {
      return failure(
        401,
        `Invalid X-Metabase-Identity: ${ctx.identity.reason}`,
      );
    }
    if (!Number.isInteger(id) || id < 1 || id > MAX_DEAL_ID) {
      return failure(404, `Deal ${ctx.params.dealId} doesn't exist.`);
    }
    return handle(ctx, {
      id,
      name: `Deal ${id}`,
      amount: id * 1000,
      stage: "negotiation",
    });
  };

function createDiscount({ body, identity, url }: Context, deal: Deal): Reply {
  const discount = isRecord(body) ? body.discount : undefined;
  // A string means a placeholder lost its type on the way.
  if (!isRecord(body) || typeof discount !== "number") {
    return failure(
      422,
      `discount must be a number, not ${JSON.stringify(discount)}.`,
    );
  }
  if (discount > MAX_ALLOWED_DISCOUNT) {
    return failure(
      422,
      `Discounts over ${MAX_ALLOWED_DISCOUNT}% aren't allowed.`,
    );
  }
  const claims = identity.claims ?? {};
  const isApprover =
    Array.isArray(claims.groups) && claims.groups.includes(APPROVER_GROUP);
  const needsApproval = discount > MAX_SELF_APPROVED_DISCOUNT;
  discounts += 1;
  return {
    status: 201,
    body: {
      ...body,
      id: `dr_${discounts}`,
      deal_id: deal.id,
      source: url.searchParams.get("source"),
      status: needsApproval && !isApprover ? "pending_approval" : "approved",
      approved_by: needsApproval && isApprover ? (claims.email ?? null) : null,
    },
  };
}

function getDeal({ url }: Context, deal: Deal): Reply {
  const fields =
    url.searchParams.get("fields")?.split(",") ?? Object.keys(deal);
  return {
    status: 200,
    body: Object.fromEntries(
      Object.entries(deal).filter(([key]) => fields.includes(key)),
    ),
  };
}

const ROUTES: {
  method: string;
  path: RegExp;
  handle: (ctx: Context) => Reply;
}[] = [
  {
    method: "POST",
    path: /^\/api\/v2\/deals\/(?<dealId>[^/]+)\/discounts$/,
    handle: crm(createDiscount),
  },
  {
    method: "GET",
    path: /^\/api\/v2\/deals\/(?<dealId>[^/]+)$/,
    handle: crm(getDeal),
  },
  {
    method: "*",
    path: /^\/echo(\/|$)/,
    handle: ({ url, params, ...received }) => ({
      status: 200,
      body: { ...received, rawQuery: url.search },
    }),
  },
];

async function respond(req: IncomingMessage): Promise<Reply> {
  const url = new URL(req.url ?? "/", `http://${req.headers.host}`);
  if (url.pathname === "/__requests") {
    return { status: 200, body: requests };
  }
  const received = {
    method: req.method ?? "",
    path: url.pathname,
    query: queryValues(url.searchParams),
    headers: req.headers,
    body: parseBody(await text(req)),
    identity: await verifyIdentity(req, url),
  };
  const route = ROUTES.find(
    ({ method, path }) =>
      (method === "*" || method === req.method) && path.test(url.pathname),
  );
  const reply =
    route === undefined
      ? failure(404, `No test route for ${req.method} ${url.pathname}.`)
      : route.handle({
          ...received,
          url,
          params: route.path.exec(url.pathname)?.groups ?? {},
        });
  requests.push({ ...received, status: reply.status });
  return reply;
}

/**
 * Starts it on 127.0.0.1:4600 with an empty request log, verifying identity tokens with `jwtSharedSecret`. Another
 * server already on the port fails the start instead of answering in its place.
 */
export async function startHttpActionsTestBackend({
  jwtSharedSecret,
}: {
  jwtSharedSecret: string;
}): Promise<null> {
  await stopHttpActionsTestBackend();
  jwtSecret = new TextEncoder().encode(jwtSharedSecret);
  requests.length = 0;
  discounts = 0;
  const started = createServer((req, res) => {
    void respond(req)
      .catch((error: unknown) => failure(500, String(error)))
      .then(({ status, body }) =>
        res
          .writeHead(status, {
            "content-type": "application/json; charset=utf-8",
          })
          .end(JSON.stringify(body)),
      );
  });
  await new Promise<void>((resolve, reject) => {
    started.once("error", reject);
    started.listen(PORT, HOST, resolve);
  });
  server = started;
  return null;
}

export function stopHttpActionsTestBackend(): Promise<null> {
  const stopping = server;
  server = null;
  return new Promise((resolve) => {
    if (stopping === null) {
      resolve(null);
    } else {
      stopping.close(() => resolve(null));
      stopping.closeAllConnections();
    }
  });
}
