import { describe, expect, it } from "bun:test";

import { mergePassedTests } from "./collect-passed-backend.ts";
import type { NormalizedTest } from "./contract.ts";

const test = (
  path: string | null | undefined,
  name: string,
  status: NormalizedTest["status"],
): NormalizedTest => ({ name, path, status });

describe("mergePassedTests", () => {
  it("keeps earlier passes and adds this attempt's, sorted and deduped, without blank lines", () => {
    expect(
      mergePassedTests(
        ["metabase.b-test/beta-test", ""],
        [
          test("metabase.a-test", "alpha-test", "passed"),
          test("metabase.b-test", "beta-test", "passed"),
        ],
      ),
    ).toEqual(["metabase.a-test/alpha-test", "metabase.b-test/beta-test"]);
  });

  it("leaves out tests that failed", () => {
    expect(
      mergePassedTests(
        [],
        [
          test("metabase.a-test", "alpha-test", "passed"),
          test("metabase.a-test", "gamma-test", "failure"),
        ],
      ),
    ).toEqual(["metabase.a-test/alpha-test"]);
  });

  it("drops an earlier pass when the test fails in this attempt", () => {
    expect(
      mergePassedTests(
        ["metabase.a-test/alpha-test"],
        [test("metabase.a-test", "alpha-test", "failure")],
      ),
    ).toEqual([]);
  });

  it("ignores passing tests with no namespace", () => {
    expect(mergePassedTests([], [test("", "orphan-test", "passed")])).toEqual(
      [],
    );
  });

  it("returns null (full rerun) when a failure has no namespace", () => {
    expect(
      mergePassedTests(
        ["metabase.b-test/beta-test"],
        [
          test("metabase.a-test", "alpha-test", "passed"),
          test(undefined, "fixture-error", "failure"),
        ],
      ),
    ).toBeNull();
  });

  it("keeps thread-arrow test names intact", () => {
    expect(
      mergePassedTests(
        [],
        [
          test(
            "metabase.util.cron-test",
            "cron-string->schedule-map-test",
            "passed",
          ),
        ],
      ),
    ).toEqual(["metabase.util.cron-test/cron-string->schedule-map-test"]);
  });
});
