import assert from "node:assert/strict";
import { after, before, describe, it } from "node:test";

import type { RunningServer } from "../src/server.ts";

import { TEST_CONFIG, startTestServer } from "./helpers.ts";

describe("GitHub mock", () => {
  let server: RunningServer;

  before(async () => {
    server = await startTestServer();
  });
  after(() => server.close());

  const createIssue = (body: unknown, headers: Record<string, string> = {}) =>
    fetch(new URL("/github/repos/metabase/support/issues", server.url), {
      method: "POST",
      headers: {
        authorization: `Bearer ${TEST_CONFIG.githubToken}`,
        accept: "application/vnd.github+json",
        "x-github-api-version": "2022-11-28",
        "content-type": "application/json",
        ...headers,
      },
      body: JSON.stringify(body),
    });

  it("creates numbered issues", async () => {
    const first = await createIssue({ title: "Broken chart", body: "Steps" });
    assert.equal(first.status, 201);
    assert.deepEqual(await first.json(), {
      number: 1,
      title: "Broken chart",
      body: "Steps",
      state: "open",
      html_url: "https://github.example/metabase/support/issues/1",
    });
    const second = await createIssue({ title: "Another" });
    assert.equal((await second.json()).number, 2);
  });

  it("answers a missing title the way GitHub does", async () => {
    const response = await createIssue({ body: "No title" });
    assert.equal(response.status, 422);
    assert.equal((await response.json()).message, "Validation Failed");
  });

  it("refuses a wrong token", async () => {
    const response = await createIssue(
      { title: "x" },
      { authorization: "Bearer nope" },
    );
    assert.equal(response.status, 401);
    assert.deepEqual(await response.json(), { message: "Bad credentials" });
  });

  it("requires the GitHub API version header", async () => {
    const response = await createIssue(
      { title: "x" },
      { "x-github-api-version": "1999-01-01" },
    );
    assert.equal(response.status, 400);
  });
});
