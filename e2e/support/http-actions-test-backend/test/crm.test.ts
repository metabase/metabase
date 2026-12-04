import assert from "node:assert/strict";
import { after, before, beforeEach, describe, it } from "node:test";

import type { RunningServer } from "../src/server.ts";

import { crmHeaders, identityToken, startTestServer } from "./helpers.ts";

describe("CRM endpoints", () => {
  let server: RunningServer;
  const discountsPath = "/api/v2/deals/42/discounts?source=metabase";

  before(async () => {
    server = await startTestServer();
  });
  after(() => server.close());
  beforeEach(() => {
    server.state.repliesByIdempotencyKey.clear();
  });

  const postDiscount = (body: unknown, headers: Record<string, string> = {}) =>
    fetch(new URL(discountsPath, server.url), {
      method: "POST",
      headers: crmHeaders(headers),
      body: JSON.stringify(body),
    });

  it("refuses a request without the CRM token", async () => {
    const response = await fetch(new URL(discountsPath, server.url), {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ discount: 10 }),
    });
    assert.equal(response.status, 401);
    assert.deepEqual(await response.json(), {
      error: { message: "The CRM API token is missing or wrong." },
    });
  });

  it("approves a small discount and records the query", async () => {
    const response = await postDiscount({
      discount: 10,
      reason: "Big customer",
    });
    assert.equal(response.status, 201);
    const body = await response.json();
    assert.equal(body.status, "approved");
    assert.equal(body.discount, 10);
    assert.equal(body.source, "metabase");
    assert.match(body.id, /^dr_\d+$/);
  });

  it("leaves a large discount pending without an identity", async () => {
    const response = await postDiscount({ discount: 20 });
    assert.equal((await response.json()).status, "pending_approval");
  });

  it("lets a Finance user approve a large discount", async () => {
    const token = identityToken(
      server.url,
      "POST",
      "/api/v2/deals/42/discounts",
    );
    const response = await postDiscount(
      { discount: 20 },
      { "x-metabase-identity": token },
    );
    const body = await response.json();
    assert.equal(body.status, "approved");
    assert.equal(body.approved_by, "jane@acme.com");
  });

  it("refuses a discount over 50 with an error message", async () => {
    const response = await postDiscount({ discount: 60 });
    assert.equal(response.status, 422);
    assert.deepEqual(await response.json(), {
      error: { message: "Discounts over 50% aren't allowed." },
    });
  });

  it("refuses a discount sent as a string, so type loss shows up", async () => {
    const response = await postDiscount({ discount: "20" });
    assert.equal(response.status, 422);
    assert.match((await response.json()).error.message, /must be a number/);
  });

  it("refuses an invalid identity header", async () => {
    const token = identityToken(
      server.url,
      "POST",
      "/api/v2/deals/42/discounts",
      {},
      "wrong-secret",
    );
    const response = await postDiscount(
      { discount: 10 },
      { "x-metabase-identity": token },
    );
    assert.equal(response.status, 401);
    assert.match((await response.json()).error.message, /signature/);
  });

  it("replays the first response for a repeated idempotency key", async () => {
    const key = { "x-idempotency-key": "same-request" };
    const first = await postDiscount({ discount: 5 }, key);
    const second = await postDiscount({ discount: 5 }, key);
    assert.equal(second.status, 201);
    assert.equal(second.headers.get("idempotent-replayed"), "true");
    assert.deepEqual(await second.json(), await first.json());
  });

  it("returns 404 for a deal that doesn't exist", async () => {
    const response = await fetch(new URL("/api/v2/deals/5000", server.url), {
      headers: crmHeaders(),
    });
    assert.equal(response.status, 404);
  });

  it("filters a deal's fields from the query", async () => {
    const response = await fetch(
      new URL("/api/v2/deals/7?fields=name,amount", server.url),
      {
        headers: crmHeaders(),
      },
    );
    assert.deepEqual(await response.json(), { name: "Deal 7", amount: 7000 });
  });

  it("accepts a DELETE with a JSON body", async () => {
    const response = await fetch(
      new URL("/api/v2/deals/7/discounts", server.url),
      {
        method: "DELETE",
        headers: crmHeaders(),
        body: JSON.stringify({ ids: ["dr_1", "dr_2"] }),
      },
    );
    assert.deepEqual(await response.json(), { deal_id: 7, deleted: 2 });
  });

  it("accepts a form body and refuses JSON on the form endpoint", async () => {
    const form = await fetch(new URL("/api/v2/notes", server.url), {
      method: "POST",
      headers: crmHeaders({
        "content-type": "application/x-www-form-urlencoded",
      }),
      body: "title=Hello&tag=a&tag=b",
    });
    assert.deepEqual(await form.json(), {
      note: { title: "Hello", tag: ["a", "b"] },
    });

    const notForm = await fetch(new URL("/api/v2/notes", server.url), {
      method: "POST",
      headers: crmHeaders(),
      body: JSON.stringify({ title: "Hello" }),
    });
    assert.equal(notForm.status, 415);
  });

  it("accepts a text body", async () => {
    const response = await fetch(new URL("/api/v2/notes/text", server.url), {
      method: "POST",
      headers: crmHeaders({ "content-type": "text/plain" }),
      body: "Just text",
    });
    assert.deepEqual(await response.json(), { text: "Just text" });
  });
});
