#!/usr/bin/env bun

// Record confirmed passes so an interrupted run can resume its original test selection.
// Tests skipped on this attempt have no JUnit entry, so keep their earlier passes.
// Hawk writes fixture errors before the namespace results. An error without a test var
// requires a full rerun so the next attempt runs the failed fixture again.

import { existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";

import { normalizeBackendJunit } from "./adapters/backend.ts";
import { selector } from "./collect-failed-backend.ts";
import type { NormalizedTest } from "./contract.ts";
import { log } from "./util.ts";

const OUTPUT_FILE = process.env.PASSED_TESTS_FILE || "target/passed-tests";

/**
 * Return the sorted test names that passed across attempts and did not fail this time.
 * Return null if a failure has no test var and the next attempt must run the full suite.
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
