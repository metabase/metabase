import assert from "node:assert/strict";
import { after, before, describe, it } from "node:test";

import type { RunningServer } from "../src/server.ts";

import { startTestServer } from "./helpers.ts";

describe("scenarios", () => {
  let server: RunningServer;

  before(async () => {
    server = await startTestServer();
  });
  after(() => server.close());

  const get = (path: string, init: RequestInit = {}) =>
    fetch(new URL(path, server.url), init);

  it("answers with any status and an error body", async () => {
    const response = await get("/scenarios/status/503", { method: "POST" });
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), {
      error: { message: "Scenario status 503" },
    });
  });

  it("answers 204 with no body", async () => {
    const response = await get("/scenarios/status/204");
    assert.equal(response.status, 204);
    assert.equal(await response.text(), "");
  });

  it("waits before answering", async () => {
    const started = Date.now();
    const response = await get("/scenarios/slow?ms=100");
    assert.ok(Date.now() - started >= 100);
    assert.deepEqual(await response.json(), { waited_ms: 100 });
  });

  it("sends a body over 1 MB", async () => {
    const response = await get("/scenarios/large?bytes=1100000");
    const body = await response.text();
    assert.ok(body.length > 1_000_000);
  });

  it("sends a plain-text error", async () => {
    const response = await get("/scenarios/text-error");
    assert.equal(response.status, 400);
    assert.match(response.headers.get("content-type") ?? "", /^text\/plain/);
    assert.equal(
      await response.text(),
      "Plain text error from the test backend",
    );
  });

  it("sends HTML where JSON is expected", async () => {
    const response = await get("/scenarios/not-json");
    assert.match(response.headers.get("content-type") ?? "", /^text\/html/);
  });

  it("redirects to another host", async () => {
    const response = await get("/scenarios/redirect", { redirect: "manual" });
    assert.equal(response.status, 302);
    assert.equal(
      response.headers.get("location"),
      "http://redirect-target.invalid/landed",
    );
  });

  it("repeats the Authorization header in its error message", async () => {
    const response = await get("/scenarios/echo-secret", {
      headers: { authorization: "Bearer secret-value" },
    });
    assert.deepEqual(await response.json(), {
      error: { message: "Rejected credentials: Bearer secret-value" },
    });
  });

  it("sends nested and dotted error paths", async () => {
    const body = await (await get("/scenarios/nested-error")).json();
    assert.equal(body.errors[0].text, "First nested error");
    assert.equal(body.error["detail.text"], "Dotted key error");
  });

  it("sends nested success fields for result paths", async () => {
    const body = await (await get("/scenarios/success-shapes")).json();
    assert.equal(body.data.items[1].name, "second");
    assert.equal(body["dotted.key"], "dotted value");
  });

  it("answers 404 for an unknown path and 405 for a wrong method", async () => {
    assert.equal((await get("/nope")).status, 404);
    assert.equal((await get("/api/v2/notes")).status, 405);
  });
});
