import {
  type Context,
  type Reply,
  type Route,
  bearerToken,
  errorReply,
  isRecord,
  json,
  mediaType,
} from "../http.ts";
import { identityUser } from "../identity.ts";

const MAX_DEAL_ID = 999;
const MAX_REASON_LENGTH = 500;
const MAX_ALLOWED_DISCOUNT = 50;
const MAX_SELF_APPROVED_DISCOUNT = 15;
const APPROVER_GROUP = "Finance";
const PRIORITIES = ["low", "normal", "high"];

type Deal = { id: number; name: string; amount: number; stage: string };

function findDeal(rawId: string | undefined): Deal | undefined {
  const id = Number(rawId);
  if (!Number.isInteger(id) || id < 1 || id > MAX_DEAL_ID) {
    return undefined;
  }
  return { id, name: `Deal ${id}`, amount: id * 1000, stage: "negotiation" };
}

function checkAccess(ctx: Context): Reply | undefined {
  if (bearerToken(ctx.req) !== ctx.config.crmApiToken) {
    return errorReply(401, "The CRM API token is missing or wrong.");
  }
  if (ctx.identity.status === "invalid") {
    return errorReply(
      401,
      `Invalid X-Metabase-Identity: ${ctx.identity.reason}`,
    );
  }
  return undefined;
}

function withDeal(ctx: Context, handle: (deal: Deal) => Reply): Reply {
  const refusal = checkAccess(ctx);
  if (refusal !== undefined) {
    return refusal;
  }
  const deal = findDeal(ctx.params.dealId);
  return deal === undefined
    ? errorReply(404, `Deal ${ctx.params.dealId} doesn't exist.`)
    : handle(deal);
}

function validateDiscountRequest(body: unknown): string | undefined {
  if (!isRecord(body)) {
    return "The body must be a JSON object.";
  }
  const { discount, reason, priority, requested_by } = body;
  if (typeof discount !== "number" || !Number.isFinite(discount)) {
    return `discount must be a number, not ${JSON.stringify(discount)}.`;
  }
  if (discount < 0 || discount > 100) {
    return "discount must be between 0 and 100.";
  }
  if (discount > MAX_ALLOWED_DISCOUNT) {
    return `Discounts over ${MAX_ALLOWED_DISCOUNT}% aren't allowed.`;
  }
  if (
    reason !== undefined &&
    (typeof reason !== "string" || reason.length > MAX_REASON_LENGTH)
  ) {
    return `reason must be a string of at most ${MAX_REASON_LENGTH} characters.`;
  }
  if (priority !== undefined && !PRIORITIES.includes(String(priority))) {
    return `priority must be one of ${PRIORITIES.join(", ")}.`;
  }
  if (requested_by !== undefined && !isRecord(requested_by)) {
    return "requested_by must be an object.";
  }
  return undefined;
}

function createDiscount(ctx: Context, deal: Deal): Reply {
  const idempotencyKey = ctx.req.headers["x-idempotency-key"];
  const replayKey =
    typeof idempotencyKey === "string"
      ? `${deal.id}:${idempotencyKey}`
      : undefined;
  const replay =
    replayKey === undefined
      ? undefined
      : ctx.state.repliesByIdempotencyKey.get(replayKey);
  if (replay !== undefined) {
    return {
      ...replay,
      headers: { ...replay.headers, "idempotent-replayed": "true" },
    };
  }

  const body = ctx.body.kind === "json" ? ctx.body.value : undefined;
  const problem = validateDiscountRequest(body);
  if (problem !== undefined || !isRecord(body)) {
    return errorReply(422, problem ?? "The body must be a JSON object.");
  }

  const user =
    ctx.identity.status === "valid"
      ? identityUser(ctx.identity.claims, ctx.config)
      : undefined;
  const isApprover =
    Array.isArray(user?.groups) && user.groups.includes(APPROVER_GROUP);
  const discount = Number(body.discount);
  const needsApproval = discount > MAX_SELF_APPROVED_DISCOUNT;

  ctx.state.discountCount += 1;
  const reply = json(201, {
    id: `dr_${ctx.state.discountCount}`,
    deal_id: deal.id,
    discount,
    reason: body.reason ?? null,
    priority: body.priority ?? "normal",
    status: needsApproval && !isApprover ? "pending_approval" : "approved",
    approved_by: needsApproval && isApprover ? (user?.email ?? null) : null,
    requested_by: body.requested_by ?? null,
    source: ctx.url.searchParams.get("source"),
  });
  if (replayKey !== undefined) {
    ctx.state.repliesByIdempotencyKey.set(replayKey, reply);
  }
  return reply;
}

function deleteDiscounts(ctx: Context, deal: Deal): Reply {
  const body = ctx.body.kind === "json" ? ctx.body.value : undefined;
  const ids = isRecord(body) ? body.ids : undefined;
  if (!Array.isArray(ids) || !ids.every((id) => typeof id === "string")) {
    return errorReply(
      400,
      "The body must be a JSON object with an ids array of strings.",
    );
  }
  return json(200, { deal_id: deal.id, deleted: ids.length });
}

function getDeal(ctx: Context, deal: Deal): Reply {
  const fields = ctx.url.searchParams.get("fields");
  if (fields === null) {
    return json(200, deal);
  }
  const wanted = new Set(fields.split(",").map((field) => field.trim()));
  return json(
    200,
    Object.fromEntries(Object.entries(deal).filter(([key]) => wanted.has(key))),
  );
}

function createFormNote(ctx: Context): Reply {
  const refusal = checkAccess(ctx);
  if (refusal !== undefined) {
    return refusal;
  }
  if (ctx.body.kind !== "form") {
    return errorReply(
      415,
      "The body must be application/x-www-form-urlencoded.",
    );
  }
  return json(201, { note: ctx.body.value });
}

function createTextNote(ctx: Context): Reply {
  const refusal = checkAccess(ctx);
  if (refusal !== undefined) {
    return refusal;
  }
  if (mediaType(ctx.req.headers["content-type"]) !== "text/plain") {
    return errorReply(415, "The body must be text/plain.");
  }
  return json(201, { text: ctx.body.kind === "text" ? ctx.body.value : "" });
}

const DEAL = /^\/api\/v2\/deals\/(?<dealId>[^/]+)$/;
const DISCOUNTS = /^\/api\/v2\/deals\/(?<dealId>[^/]+)\/discounts$/;

export const crmRoutes: Route[] = [
  {
    method: "GET",
    path: DEAL,
    handle: (ctx) => withDeal(ctx, (deal) => getDeal(ctx, deal)),
  },
  {
    method: "POST",
    path: DISCOUNTS,
    handle: (ctx) => withDeal(ctx, (deal) => createDiscount(ctx, deal)),
  },
  {
    method: "DELETE",
    path: DISCOUNTS,
    handle: (ctx) => withDeal(ctx, (deal) => deleteDiscounts(ctx, deal)),
  },
  { method: "POST", path: /^\/api\/v2\/notes$/, handle: createFormNote },
  { method: "POST", path: /^\/api\/v2\/notes\/text$/, handle: createTextNote },
];
