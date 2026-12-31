import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "fs";
import { tmpdir } from "os";
import { dirname, join } from "path";

import { backendTestSeconds } from "./backend-test-seconds";

describe("backend-test-seconds", () => {
  let dir: string;

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "seconds-"));
  });

  afterEach(() => {
    rmSync(dir, { recursive: true });
  });

  const report = (path: string, namespace: string, seconds: string) => {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(
      join(dir, path),
      `<?xml version='1.0' encoding='UTF-8'?>
<testsuite name="${namespace}" time="${seconds}" timestamp="2026-12-29T01:10:12Z" tests="1" errors="0" failures="0">
<testcase classname="${namespace}" name="a-test" time="99.0" assertions="1"></testcase>
</testsuite>`,
    );
  };

  it("lists the time of each namespace, from the reports of all copies", () => {
    report("junit/copy-2/b.xml", "metabase.b-test", "12.345");
    report("junit/copy-1/a.xml", "metabase.a-test", "0.004");
    writeFileSync(join(dir, "junit/copy-1/mb_hawk_summary.json"), "{}");
    expect(backendTestSeconds([join(dir, "junit")])).toMatch(
      /^;[^{]*\{metabase\.a-test 0\.0\n metabase\.b-test 12\.3\}\n$/,
    );
  });

  it("takes the median of several runs, each in a directory of its own", () => {
    ["1.0", "9.0", "2.0"].forEach((seconds, run) =>
      report(`run-${run}/a.xml`, "metabase.a-test", seconds),
    );
    report("run-0/b.xml", "metabase.b-test", "4.0");
    const runs = [0, 1, 2].map((run) => join(dir, `run-${run}`));
    expect(backendTestSeconds(runs)).toMatch(
      /\{metabase\.a-test 2\.0\n metabase\.b-test 4\.0\}\n$/,
    );
  });

  it("leaves out errors that belong to no namespace", () => {
    report("a.xml", "metabase.a-test", "1.0");
    writeFileSync(
      join(dir, "mb_hawk_errors_outside_tests.xml"),
      `<testsuite name="mb.hawk.var-less-errors" tests="1" errors="1" failures="0"></testsuite>`,
    );
    expect(backendTestSeconds([dir])).toMatch(/\{metabase\.a-test 1\.0\}\n$/);
  });

  it("refuses to write an empty map when no directory is named", () => {
    expect(() => backendTestSeconds([])).toThrow(/at least one directory/i);
  });

  it("refuses directories without reports", () => {
    expect(() => backendTestSeconds([dir])).toThrow(/no test reports/i);
  });
});
