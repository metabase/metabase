#!/usr/bin/env bun

// Backend resume collector. Runs as a post-test CI step after a backend/driver
// run that stopped before the end, at its deadline or killed, and writes every
// test var known to have passed, one `ns/var` per line. A rerun passes the file to the test runner as
// `:skip-tests-file`, which makes hawk ignore those vars, so the rerun runs the
// job's own selection minus what already passed.
//
// This is what lets a run that stopped early resume. The failed-test selector
// (`collect-failed-backend.ts`) can't describe such a run: the tests that never
// started have no JUnit entry at all. hawk writes one JUnit file per namespace
// when the namespace finishes, so after a stop the files cover every namespace
// that finished, and the rest run again.
//
// The file accumulates across attempts. On a rerun the caller restores the
// previous attempt's file first; its names are kept, because the rerun skipped
// those tests and its own JUnit doesn't mention them.
//
// A failure that can't be tied to a var (a fixture error, in hawk's
// `mb_hawk_fixture_errors.<namespace>.xml`) removes the file, so the rerun runs
// the full suite. Hawk writes a namespace's fixture errors before its results,
// so a namespace that finished before the stop has them on disk too. Keeping the passes would skip that namespace's tests, and with them
// the fixture that failed.
//
// Run directly with bun (no build step):  bun src/collect-passed-backend.ts

import { existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";

import { normalizeBackendJunit } from "./adapters/backend.ts";
import { selector } from "./collect-failed-backend.ts";
import type { NormalizedTest } from "./contract.ts";
import { log } from "./util.ts";

const OUTPUT_FILE = process.env.PASSED_TESTS_FILE || "target/passed-tests";

/**
 * Merge the names that passed in this attempt into those `previous` attempts
 * recorded, or null to signal "rerun the full suite" when a failure can't be
 * tied to a var. A name that failed in this attempt is dropped even if an
 * earlier attempt recorded it, so it runs again. Pure, so it's the unit-tested
 * core.
 */
export function mergePassedTests(
  previous: string[],
  tests: NormalizedTest[],
): string[] | null {
  const passed = new Set(previous.map((s) => s.trim()).filter((s) => s !== ""));
  const failed = new Set<string>();
  for (const test of tests) {
    const name = selector(test);
    if (test.status === "passed") {
      if (name !== null) {
        passed.add(name);
      }
    } else if (name === null) {
      return null;
    } else {
      failed.add(name);
    }
  }
  return [...passed].filter((name) => !failed.has(name)).sort();
}

function main(): void {
  log("backend resume collector starting");
  const previous = existsSync(OUTPUT_FILE)
    ? readFileSync(OUTPUT_FILE, "utf8").split("\n")
    : [];
  const names = mergePassedTests(previous, normalizeBackendJunit(false));
  if (names === null) {
    rmSync(OUTPUT_FILE, { force: true });
    log(
      `not writing ${OUTPUT_FILE}: a failure has no test var — caller should rerun the full suite`,
    );
    return;
  }
  writeFileSync(OUTPUT_FILE, names.length > 0 ? `${names.join("\n")}\n` : "");
  log(`wrote ${OUTPUT_FILE}: ${names.length} passed test(s)`);
}

if (import.meta.main) {
  main();
}
