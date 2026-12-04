import assert from "node:assert/strict";
import { after, before, beforeEach, describe, it } from "node:test";

import type { RunningServer } from "../src/server.ts";

import { startTestServer } from "./helpers.ts";

describe("echo and the request log", () => {
  let server: RunningServer;

  before(async () => {
    server = await startTestServer();
  });
  after(() => server.close());
  beforeEach(async () => {
    await fetch(new URL("/__requests", server.url), { method: "DELETE" });
  });

  const echo = async (path: string, init: RequestInit = {}) =>
    (await fetch(new URL(path, server.url), init)).json();

  it("keeps a JSON body's value types", async () => {
    const body = await echo("/echo/deals", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        discount: 20,
        approved: false,
        tags: ["a"],
        note: null,
      }),
    });
    assert.equal(body.bodyKind, "json");
    assert.deepEqual(body.body, {
      discount: 20,
      approved: false,
      tags: ["a"],
      note: null,
    });
  });

  it("shows the raw and decoded path, and repeated query keys", async () => {
    const body = await echo("/echo/a%2Fb%20c?tag=x&tag=y&q=1");
    assert.equal(body.rawPath, "/echo/a%2Fb%20c");
    assert.equal(body.path, "/echo/a/b c");
    assert.deepEqual(body.query, { tag: ["x", "y"], q: "1" });
  });

  it("parses form and text bodies", async () => {
    const form = await echo("/echo", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: "a=1&b=two",
    });
    assert.deepEqual(form.body, { a: "1", b: "two" });

    const text = await echo("/echo", {
      method: "PUT",
      headers: { "content-type": "text/plain" },
      body: "raw text",
    });
    assert.equal(text.body, "raw text");
  });

  it("reports a POST with no body", async () => {
    const body = await echo("/echo", { method: "POST" });
    assert.equal(body.bodyKind, "none");
    assert.equal(body.contentType, null);
    assert.equal(body.contentLength, "0");
  });

  it("logs requests, newest last, and clears the log", async () => {
    await echo("/echo/first");
    await echo("/echo/second", { method: "DELETE" });
    const logged = await echo("/__requests");
    assert.deepEqual(
      logged.map((entry: { method: string; path: string; status: number }) => [
        entry.method,
        entry.path,
        entry.status,
      ]),
      [
        ["GET", "/echo/first", 200],
        ["DELETE", "/echo/second", 200],
      ],
    );
    assert.deepEqual(await echo("/__requests?limit=1"), [logged[1]]);

    await fetch(new URL("/__requests", server.url), { method: "DELETE" });
    assert.deepEqual(await echo("/__requests"), []);
  });
});
