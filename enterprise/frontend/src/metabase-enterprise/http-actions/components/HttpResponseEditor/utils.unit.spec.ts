import { createMockActionTestResult } from "metabase-types/api/mocks";

import { getOverriddenCacheDirective } from "./utils";

describe("getOverriddenCacheDirective", () => {
  it.each<[Record<string, unknown>, string | undefined]>([
    [{ "Cache-Control": "no-store" }, "no-store"],
    [{ "cache-control": "PRIVATE, max-age=0" }, "PRIVATE"],
    [{ "Cache-Control": "public, max-age=30" }, "max-age=30"],
    [
      { "Cache-Control": ["public", 'private="Set-Cookie"'] },
      'private="Set-Cookie"',
    ],
    [{ "Cache-Control": "no-cache, max-age=60" }, undefined],
  ])(
    "finds in %j what a cache of 60 seconds overrides: %s",
    (headers, directive) => {
      const run = createMockActionTestResult({
        response: {
          status: 200,
          headers,
          body: {},
          content_type: "application/json",
          truncated: false,
        },
      });
      expect(getOverriddenCacheDirective(run, 60)).toBe(directive);
    },
  );
});
