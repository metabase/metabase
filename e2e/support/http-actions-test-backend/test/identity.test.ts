import assert from "node:assert/strict";
import { after, before, describe, it } from "node:test";

import { TOKEN_USE_CLAIM } from "../src/identity.ts";
import type { RunningServer } from "../src/server.ts";

import { identityToken, startTestServer } from "./helpers.ts";

describe("identity verification", () => {
  let server: RunningServer;
  const path = "/identity/whoami";

  before(async () => {
    server = await startTestServer();
  });
  after(() => server.close());

  const whoami = (token: string | undefined, method = "GET") =>
    fetch(new URL(path, server.url), {
      method,
      headers: token === undefined ? {} : { "x-metabase-identity": token },
    });

  const reasonFor = async (token: string, method = "GET"): Promise<string> => {
    const response = await whoami(token, method);
    assert.equal(response.status, 401);
    return (await response.json()).error.message;
  };

  it("returns the user of a valid token", async () => {
    const response = await whoami(identityToken(server.url, "GET", path));
    assert.equal(response.status, 200);
    assert.deepEqual((await response.json()).user, {
      email: "jane@acme.com",
      first_name: "Jane",
      last_name: "Doe",
      groups: ["Finance", "All Users"],
    });
  });

  it("refuses a missing header", async () => {
    const response = await whoami(undefined);
    assert.equal(response.status, 401);
  });

  it("refuses a token signed with another secret", async () => {
    const token = identityToken(server.url, "GET", path, {}, "another-secret");
    assert.match(await reasonFor(token), /signature/);
  });

  it("refuses a token without the identity marker, which would be a login token", async () => {
    const token = identityToken(server.url, "GET", path, {
      [TOKEN_USE_CLAIM]: undefined,
    });
    assert.match(await reasonFor(token), /metabase\/token_use/);
  });

  it("refuses an expired token", async () => {
    const past = Math.floor(Date.now() / 1000) - 600;
    const token = identityToken(server.url, "GET", path, {
      iat: past,
      exp: past + 60,
    });
    assert.match(await reasonFor(token), /expired/);
  });

  it("refuses a token for another host", async () => {
    const token = identityToken(server.url, "GET", path, {
      aud: "crm.example.com",
    });
    assert.match(await reasonFor(token), /aud/);
  });

  it("refuses a token minted for another method", async () => {
    const token = identityToken(server.url, "POST", path);
    assert.match(await reasonFor(token, "GET"), /htm/);
  });

  it("refuses a token minted for another URL", async () => {
    const token = identityToken(server.url, "GET", "/identity/other");
    assert.match(await reasonFor(token), /htu/);
  });

  it("refuses a token signed with alg none", async () => {
    const header = Buffer.from(
      JSON.stringify({ alg: "none", typ: "JWT" }),
    ).toString("base64url");
    const claims = Buffer.from(JSON.stringify({ email: "x@y.z" })).toString(
      "base64url",
    );
    assert.match(await reasonFor(`${header}.${claims}.`), /HS256/);
  });

  it("matches htu without the request's query string", async () => {
    const response = await fetch(new URL(`${path}?x=1`, server.url), {
      headers: {
        "x-metabase-identity": identityToken(server.url, "GET", path),
      },
    });
    assert.equal(response.status, 200);
  });

  it("refuses an htu that carries a query", async () => {
    const token = identityToken(server.url, "GET", `${path}?x=1`);
    assert.match(await reasonFor(token), /query or fragment/);
  });
});
