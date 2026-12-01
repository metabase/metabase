#!/usr/bin/env bun

// Backend resume collector. Runs as a post-test CI step after a failed
// backend/driver run, and writes every test var known to have passed, one
// `ns/var` per line. A rerun passes the file to the test runner as
// `:skip-tests-file`, which makes hawk ignore those vars, so the rerun runs the
// job's own selection minus what already passed.
//
// This is what lets a run that stopped at its deadline resume. The failed-test
// selector (`collect-failed-backend.ts`) can't describe such a run: the tests
// that never started have no JUnit entry at all. hawk writes one JUnit file per
// namespace when the namespace finishes, so after a deadline the files cover
// every namespace that finished, and the rest run again.
//
// The file accumulates across attempts. On a rerun the caller restores the
// previous attempt's file first; its names are kept, because the rerun skipped
// those tests and its own JUnit doesn't mention them.
//
// Run directly with bun (no build step):  bun src/collect-passed-backend.ts

import { existsSync, readFileSync, writeFileSync } from "node:fs";

import { normalizeBackendJunit } from "./adapters/backend.ts";
import type { NormalizedTest } from "./contract.ts";
import { log } from "./util.ts";

const OUTPUT_FILE = process.env.PASSED_TESTS_FILE || "target/passed-tests";

const selector = (test: NormalizedTest): string | null => {
  const ns = (test.path || "").trim();
  const name = (test.name || "").trim();
  return ns && name ? `${ns}/${name}` : null;
};

/**
 * Merge the names that passed in this attempt into those `previous` attempts
 * recorded. A name that failed in this attempt is dropped even if an earlier
 * attempt recorded it, so it runs again. Pure, so it's the unit-tested core.
 */
export function mergePassedTests(
  previous: string[],
  tests: NormalizedTest[],
): string[] {
  const failed = new Set(
    tests
      .filter((test) => test.status !== "passed")
      .map(selector)
      .filter((s): s is string => s !== null),
  );
  const passed = tests
    .filter((test) => test.status === "passed")
    .map(selector)
    .filter((s): s is string => s !== null);
  const names = new Set(
    [...previous, ...passed]
      .map((s) => s.trim())
      .filter((s) => s !== "" && !failed.has(s)),
  );
  return [...names].sort();
}

function main(): void {
  log("backend resume collector starting");
  const previous = existsSync(OUTPUT_FILE)
    ? readFileSync(OUTPUT_FILE, "utf8").split("\n")
    : [];
  const names = mergePassedTests(previous, normalizeBackendJunit(false));
  writeFileSync(OUTPUT_FILE, names.length > 0 ? `${names.join("\n")}\n` : "");
  log(`wrote ${OUTPUT_FILE}: ${names.length} passed test(s)`);
}

if (import.meta.main) {
  main();
}
