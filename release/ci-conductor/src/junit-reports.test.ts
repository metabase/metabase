import { afterEach, beforeEach, describe, expect, it } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { normalizeBackendJunit } from "./adapters/backend.ts";
import { normalizeFrontendJunit } from "./adapters/frontend.ts";
import { buildOnlySelector } from "./collect-failed-backend.ts";
import { mergePassedTests } from "./collect-passed-backend.ts";
import { junitFailuresToFailedTests } from "./quarantine.ts";

describe("JUnit reporting and rerun decisions", () => {
  let dir: string;
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "ci-conductor-reports-"));
  });
  afterEach(() => rmSync(dir, { recursive: true, force: true }));

  it("keeps failed vars out of the resume list even when the assertion prints XML", () => {
    const assertion = 'expected: "</testcase>"\n  actual: "</failure>"';
    writeFileSync(
      join(dir, "example.xml"),
      `<testsuite>
      <testcase classname="example" name="xml-test">
        <failure><![CDATA[${assertion}]]></failure>
      </testcase>
      <testcase classname="example" name="passing-test"/>
      <testcase classname="example" name="setup-test"><error message="setup failed"/></testcase>
    </testsuite>`,
    );
    const failures = normalizeBackendJunit(true, dir);
    expect(buildOnlySelector(failures)).toBe(
      "[example/setup-test example/xml-test]",
    );
    expect(failures[0].stack).toBe(assertion);
    const previous = [
      "example/xml-test",
      "example/setup-test",
      "other/earlier-test",
    ];
    expect(
      mergePassedTests(previous, normalizeBackendJunit(false, dir)),
    ).toEqual(["example/passing-test", "other/earlier-test"]);
  });

  it("falls back to a full rerun for a bodyless fixture error without a namespace", () => {
    writeFileSync(
      join(dir, "fixture.xml"),
      `<testsuite>
      <testcase classname="example" name="first"><failure>expected 1</failure></testcase>
      <testcase name="fixture"><error message="setup failed" /></testcase>
    </testsuite>`,
    );
    expect(buildOnlySelector(normalizeBackendJunit(true, dir))).toBeNull();
    expect(
      mergePassedTests(["example/old"], normalizeBackendJunit(false, dir)),
    ).toBeNull();
  });

  it("reports only the real frontend failure when the console contains a JUnit example", () => {
    writeFileSync(
      join(dir, "jest.xml"),
      `<testsuites><testsuite>
      <testcase classname="view" name="renders" file="view.spec.tsx"/>
      <testcase classname="view" name="updates" file="view.spec.tsx"><failure>failed</failure></testcase>
      <system-out><![CDATA[<testcase name="example"><failure>example</failure></testcase>]]></system-out>
    </testsuite></testsuites>`,
    );
    expect(
      junitFailuresToFailedTests(normalizeFrontendJunit(true, dir, "jest.xml")),
    ).toEqual([
      { test_path: "view", test_name: "updates", file_path: "view.spec.tsx" },
    ]);
    expect(
      normalizeFrontendJunit(false, dir, "jest.xml").map((t) => t.status),
    ).toEqual(["passed", "failure"]);
  });
});
