import {
  afterEach,
  beforeEach,
  describe,
  expect,
  it,
  mock,
  spyOn,
} from "bun:test";

import type { NormalizedTest } from "./contract.ts";
import { reportTestFailures } from "./transport.ts";

const ENV_KEYS = [
  "CI_CONDUCTOR_BASE_URL",
  "CI_CONDUCTOR_WEBHOOK_SECRET",
  "REPO_ID",
  "GITHUB_REPOSITORY_ID",
] as const;

const failure: NormalizedTest = { name: "fails", status: "failure" };

describe("reportTestFailures repo_id", () => {
  const originalLog = console.log;
  const originalEnv = Object.fromEntries(
    ENV_KEYS.map((key) => [key, process.env[key]]),
  );

  beforeEach(() => {
    console.log = () => {};
    for (const key of ENV_KEYS) {
      delete process.env[key];
    }
    process.env.CI_CONDUCTOR_BASE_URL = "https://ci-conductor.example";
  });

  afterEach(() => {
    mock.restore();
    console.log = originalLog;
    for (const key of ENV_KEYS) {
      const value = originalEnv[key];
      if (value === undefined) {
        delete process.env[key];
      } else {
        process.env[key] = value;
      }
    }
  });

  async function postedRepoId(): Promise<unknown> {
    const spy = spyOn(globalThis, "fetch").mockResolvedValue(
      new Response("", { status: 200 }),
    );
    await reportTestFailures([failure], "be-tests");
    expect(spy).toHaveBeenCalledTimes(1);
    const body: unknown = JSON.parse(String(spy.mock.calls[0]?.[1]?.body));
    return typeof body === "object" && body !== null && "repo_id" in body
      ? body.repo_id
      : undefined;
  }

  it("prefers REPO_ID", async () => {
    process.env.REPO_ID = "111";
    process.env.GITHUB_REPOSITORY_ID = "222";

    expect(await postedRepoId()).toBe(111);
  });

  it("falls back to GITHUB_REPOSITORY_ID when REPO_ID is unset", async () => {
    process.env.GITHUB_REPOSITORY_ID = "222";

    expect(await postedRepoId()).toBe(222);
  });

  it("falls back to GITHUB_REPOSITORY_ID when REPO_ID is blank", async () => {
    process.env.REPO_ID = "";
    process.env.GITHUB_REPOSITORY_ID = "222";

    expect(await postedRepoId()).toBe(222);
  });

  it("sends null when neither is set", async () => {
    expect(await postedRepoId()).toBeNull();
  });
});
