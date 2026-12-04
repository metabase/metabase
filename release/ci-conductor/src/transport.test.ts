import { afterEach, describe, expect, it, mock, spyOn } from "bun:test";

import type { NormalizedTest } from "./contract.ts";
import { reportTestFailures } from "./transport.ts";

const originalEnv = { ...process.env };

const sampleTest: NormalizedTest = {
  name: "foo-test",
  path: "metabase.foo-test",
  file: "test/metabase/foo_test.clj",
  status: "failure",
  message: "expected 1 to equal 2",
  stack: null,
  duration: 42,
};

afterEach(() => {
  mock.restore();
  for (const key of Object.keys(process.env)) {
    if (!(key in originalEnv)) {
      delete process.env[key];
    }
  }
  Object.assign(process.env, originalEnv);
});

describe("reportTestFailures", () => {
  it("strips refs/heads/ from TARGET_BRANCH when reporting merge_group failures", async () => {
    const requests: { url: string; body: Record<string, unknown> }[] = [];
    const { preconnect } = globalThis.fetch;
    spyOn(globalThis, "fetch").mockImplementation(
      Object.assign(
        async (input: RequestInfo | URL, init?: RequestInit) => {
          requests.push({
            url: String(input),
            body: JSON.parse(String(init?.body)),
          });
          return new Response("", { status: 200 });
        },
        { preconnect },
      ),
    );

    process.env.CI_CONDUCTOR_BASE_URL = "https://conductor.example.test";
    process.env.TARGET_BRANCH = "refs/heads/master";
    process.env.COMMIT_SHA = "deadbeef";

    await reportTestFailures([sampleTest], "be-tests");

    expect(requests).toHaveLength(1);
    expect(requests[0]?.url).toBe(
      "https://conductor.example.test/webhooks/failed-tests",
    );
    expect(requests[0]?.body.target_branch).toBe("master");
    expect(requests[0]?.body.sha).toBe("deadbeef");
  });
});
