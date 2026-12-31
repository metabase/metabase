import {
  afterEach,
  beforeEach,
  describe,
  expect,
  it,
  mock,
  spyOn,
} from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import type { NormalizedTest } from "./contract.ts";
import * as retry from "./fetchWithRetry.ts";
import {
  type FailedTest,
  type GateResult,
  type QuarantineEntry,
  type QuarantineReport,
  applyQuarantineGate,
  checkQuarantineGate,
  compareFailedToQuarantine,
  fetchQuarantine,
  junitFailuresToFailedTests,
  matchKey,
  quarantinedSuiteGlob,
  suiteMatchesGlob,
  testSearchUrl,
} from "./quarantine.ts";

const failed = (
  test_name: string,
  test_path: string | null = "Suite",
  file_path: string | null = "e2e/test/foo.cy.spec.ts",
): FailedTest => ({ test_name, test_path, file_path });

const quarantined = (
  test_name: string,
  test_path = "Suite",
  file_path = "e2e/test/foo.cy.spec.ts",
  permalink = `https://conductor.example.com/tests/${test_name}`,
): QuarantineEntry => ({
  test_name,
  test_path,
  file_path,
  permalink,
  test_suite: "e2e",
});

describe("compareFailedToQuarantine", () => {
  it("puts every failure in `unquarantined` when nothing is quarantined", () => {
    const failures = [failed("a"), failed("b")];

    const { quarantined: q, unquarantined } = compareFailedToQuarantine(
      failures,
      [],
    );

    expect(q).toEqual([]);
    expect(unquarantined).toEqual(failures);
  });

  it("puts every failure in `quarantined` when all are listed, as list entries", () => {
    const entries = [quarantined("a"), quarantined("b")];

    const { quarantined: q, unquarantined } = compareFailedToQuarantine(
      [failed("a"), failed("b")],
      entries,
    );

    expect(q).toEqual(entries);
    expect(unquarantined).toEqual([]);
  });

  it("partitions a mixed set", () => {
    const b = failed("b");
    const entryA = quarantined("a");
    const entryC = quarantined("c");

    const { quarantined: q, unquarantined } = compareFailedToQuarantine(
      [failed("a"), b, failed("c")],
      [entryA, entryC],
    );

    expect(q).toEqual([entryA, entryC]);
    expect(unquarantined).toEqual([b]);
  });

  it("returns matches in the order the failures came in", () => {
    const entryA = quarantined("a");
    const entryB = quarantined("b");

    const { quarantined: q } = compareFailedToQuarantine(
      [failed("b"), failed("a")],
      [entryA, entryB],
    );

    expect(q).toEqual([entryB, entryA]);
  });

  it("returns two empty buckets for no failures", () => {
    expect(compareFailedToQuarantine([], [quarantined("a")])).toEqual({
      quarantined: [],
      unquarantined: [],
    });
  });

  it("matches on all three fields — same name, different file is not a match", () => {
    const failure = failed("a", "Suite", "e2e/test/foo.cy.spec.ts");

    const { unquarantined } = compareFailedToQuarantine(
      [failure],
      [quarantined("a", "Suite", "e2e/test/bar.cy.spec.ts")],
    );

    expect(unquarantined).toEqual([failure]);
  });

  it("matches on all three fields — same name/file, different describe path is not a match", () => {
    const failure = failed("a", "Suite > inner");

    const { unquarantined } = compareFailedToQuarantine(
      [failure],
      [quarantined("a", "Suite > other")],
    );

    expect(unquarantined).toEqual([failure]);
  });

  it("treats a null path on the failure as an empty string for matching", () => {
    const entry = quarantined("a", "", "");

    const { quarantined: q } = compareFailedToQuarantine(
      [failed("a", null, null)],
      [entry],
    );

    expect(q).toEqual([entry]);
  });
});

describe("matchKey", () => {
  it("normalizes null/undefined paths to empty strings", () => {
    expect(
      matchKey({ filePath: null, testPath: undefined, testName: "a" }),
    ).toBe(matchKey({ filePath: "", testPath: "", testName: "a" }));
  });

  it("does not collide when a boundary between fields shifts", () => {
    // ["a", "b", "c"] vs ["ab", "", "c"] must stay distinct.
    expect(matchKey({ filePath: "a", testPath: "b", testName: "c" })).not.toBe(
      matchKey({ filePath: "ab", testPath: "", testName: "c" }),
    );
  });
});

describe("testSearchUrl", () => {
  const base = "https://conductor.coredev.metabase.com";

  it("searches the full `test_path › test_name` title", () => {
    expect(
      testSearchUrl(
        base,
        failed(
          "should be able to view and revert document revisions",
          "documents › revision history",
        ),
      ),
    ).toBe(
      "https://conductor.coredev.metabase.com/tests?q=should+be+able+to+view+and+revert+document+revisions",
    );
  });

  it("takes a quarantine entry just as happily as a failure", () => {
    expect(testSearchUrl(base, quarantined("a test", "Suite"))).toBe(
      `${base}/tests?q=a+test`,
    );
  });

  it("trims a trailing slash off the base url", () => {
    expect(testSearchUrl(`${base}//`, failed("a test", null))).toBe(
      `${base}/tests?q=a+test`,
    );
  });

  it("escapes characters that would otherwise break out of the query string", () => {
    expect(testSearchUrl(base, failed(`#1 "a" & b`, null))).toBe(
      `${base}/tests?q=%231+%22a%22+%26+b`,
    );
  });
});

describe("junitFailuresToFailedTests", () => {
  it("renames name/path/file to the gate's identity fields", () => {
    const tests: NormalizedTest[] = [
      {
        name: "renders the table",
        path: "metabase.viz-test",
        file: "viz_test.clj",
        status: "failure",
      },
    ];

    expect(junitFailuresToFailedTests(tests)).toEqual([
      {
        test_name: "renders the table",
        test_path: "metabase.viz-test",
        file_path: "viz_test.clj",
      },
    ]);
  });

  it("defaults a missing path/file to null", () => {
    const tests: NormalizedTest[] = [{ name: "a", status: "failure" }];

    expect(junitFailuresToFailedTests(tests)).toEqual([
      { test_name: "a", test_path: null, file_path: null },
    ]);
  });

  it("treats an absent status as a failure (JUnit only emits failures)", () => {
    const tests: NormalizedTest[] = [{ name: "a" }];

    expect(junitFailuresToFailedTests(tests)).toHaveLength(1);
  });

  it("drops a non-failure row defensively", () => {
    const tests: NormalizedTest[] = [
      { name: "broke", status: "failure" },
      { name: "recovered", status: "passed" },
    ];

    expect(junitFailuresToFailedTests(tests)).toEqual([
      { test_name: "broke", test_path: null, file_path: null },
    ]);
  });
});

describe("suiteMatchesGlob", () => {
  it("matches a bare name anywhere in the suite, without wildcards", () => {
    expect(suiteMatchesGlob("be-tests-athena-ee", "athena")).toBe(true);
  });

  it("matches case-insensitively", () => {
    expect(suiteMatchesGlob("be-tests-athena-ee", "ATHENA")).toBe(true);
  });

  it("expands `*` and `?`", () => {
    expect(suiteMatchesGlob("be-tests-java-21-mbql", "be-tests-*-mbql")).toBe(
      true,
    );
    expect(suiteMatchesGlob("e2e-3", "e2e-?")).toBe(true);
    expect(suiteMatchesGlob("e2e-12", "e2e-?")).toBe(true); // unanchored
  });

  it("expands `{a,b}` alternations", () => {
    expect(suiteMatchesGlob("fe-tests-unit", "{be,fe}-tests")).toBe(true);
    expect(suiteMatchesGlob("e2e", "{be,fe}-tests")).toBe(false);
  });

  it("treats regex metacharacters in the rule as literals", () => {
    expect(suiteMatchesGlob("be-tests-mbql", "be.tests")).toBe(false);
    expect(suiteMatchesGlob("be.tests-mbql", "be.tests")).toBe(true);
  });

  it("never matches on an empty or whitespace-only rule", () => {
    expect(suiteMatchesGlob("e2e", "")).toBe(false);
    expect(suiteMatchesGlob("e2e", "   ")).toBe(false);
  });

  it("compiles an unbalanced brace instead of throwing", () => {
    expect(suiteMatchesGlob("be-tests", "{be,fe")).toBe(true);
  });
});

describe("quarantinedSuiteGlob", () => {
  it("returns the rule that covers the suite", () => {
    expect(quarantinedSuiteGlob("be-tests-athena-ee", ["e2e", "athena"])).toBe(
      "athena",
    );
  });

  it("returns undefined when no rule covers the suite", () => {
    expect(quarantinedSuiteGlob("be-tests-athena-ee", ["e2e"])).toBeUndefined();
    expect(quarantinedSuiteGlob("be-tests-athena-ee", [])).toBeUndefined();
  });
});

describe("fetchQuarantine", () => {
  const originalLog = console.log;
  const originalError = console.error;
  const originalRepository = process.env.GITHUB_REPOSITORY;
  let logged: string[] = [];

  beforeEach(() => {
    logged = [];
    delete process.env.GITHUB_REPOSITORY;
    console.log = (...args: unknown[]) => {
      logged.push(args.map(String).join(" "));
    };
    console.error = () => {};
  });

  afterEach(() => {
    mock.restore();
    console.log = originalLog;
    console.error = originalError;
    if (originalRepository === undefined) {
      delete process.env.GITHUB_REPOSITORY;
    } else {
      process.env.GITHUB_REPOSITORY = originalRepository;
    }
  });

  function respondWith(outcome: Response | Error) {
    return spyOn(retry, "fetchWithRetry").mockImplementation(async () => {
      if (outcome instanceof Error) {
        throw outcome;
      }
      return outcome;
    });
  }

  type FetchWithRetrySpy = ReturnType<typeof respondWith>;

  function requestOf(spy: FetchWithRetrySpy) {
    const call = spy.mock.calls[0];
    if (!call) {
      throw new Error("fetchWithRetry was not called");
    }
    const [input, init = {}] = call;
    return { input, init };
  }

  function shouldRetryOf(spy: FetchWithRetrySpy) {
    const { shouldRetry } = requestOf(spy).init;
    if (!shouldRetry) {
      throw new Error("fetchQuarantine passed no shouldRetry");
    }
    return shouldRetry;
  }

  const okList = (entries: QuarantineEntry[], suites?: string[]) =>
    new Response(JSON.stringify({ tests: entries, suites }), { status: 200 });
  const status = (code: number) => new Response("", { status: code });

  const list = (entries: QuarantineEntry[], suites: string[] = []) => ({
    tests: entries,
    suites,
  });

  const fetchList = (opts: { secret?: string } = {}) =>
    fetchQuarantine({
      baseUrl: "https://ci-conductor.example",
      suite: "e2e",
      ...opts,
    });

  it("requests the suite's list from /api/quarantine once", async () => {
    const spy = respondWith(okList([]));

    await fetchQuarantine({
      baseUrl: "https://ci-conductor.example//",
      suite: "be tests&more",
    });

    expect(spy).toHaveBeenCalledTimes(1);
    expect(requestOf(spy).input).toBe(
      "https://ci-conductor.example/api/quarantine?suite=be%20tests%26more&repo=metabase%2Fmetabase",
    );
  });

  it("scopes the request to GITHUB_REPOSITORY when it is set", async () => {
    process.env.GITHUB_REPOSITORY = "metabase/other repo";
    const spy = respondWith(okList([]));

    await fetchList();

    expect(requestOf(spy).input).toBe(
      "https://ci-conductor.example/api/quarantine?suite=e2e&repo=metabase%2Fother%20repo",
    );
  });

  it("falls back to metabase/metabase when GITHUB_REPOSITORY is blank", async () => {
    process.env.GITHUB_REPOSITORY = "";
    const spy = respondWith(okList([]));

    await fetchList();

    expect(requestOf(spy).input).toBe(
      "https://ci-conductor.example/api/quarantine?suite=e2e&repo=metabase%2Fmetabase",
    );
  });

  it("sends the secret header when given a secret", async () => {
    const spy = respondWith(okList([]));

    await fetchList({ secret: "shh" });

    expect(requestOf(spy).init.headers).toEqual({ "x-internal-secret": "shh" });
  });

  it("sends no secret header without a secret", async () => {
    const spy = respondWith(okList([]));

    await fetchList();

    expect(requestOf(spy).init.headers).toEqual({});
  });

  it("asks for 3 attempts, a 500ms backoff base and a 15s timeout", async () => {
    const spy = respondWith(okList([]));

    await fetchList();

    expect(requestOf(spy).init).toMatchObject({
      retries: 2,
      baseDelay: 500,
      timeout: 15_000,
    });
  });

  it("retries a 5xx and a 429", async () => {
    const spy = respondWith(okList([]));
    await fetchList();
    const shouldRetry = shouldRetryOf(spy);

    for (const code of [500, 502, 503, 504, 429]) {
      expect(shouldRetry(status(code))).toBe(true);
    }
  });

  it("does not retry a 4xx — the request itself is wrong — or a success", async () => {
    const spy = respondWith(okList([]));
    await fetchList();
    const shouldRetry = shouldRetryOf(spy);

    for (const code of [200, 400, 401, 403, 404]) {
      expect(shouldRetry(status(code))).toBe(false);
    }
  });

  it("logs each non-ok status it is asked about, and nothing for a success", async () => {
    const spy = respondWith(okList([]));
    await fetchList();
    const shouldRetry = shouldRetryOf(spy);

    shouldRetry(status(200));
    expect(logged).toEqual([]);

    shouldRetry(status(502));
    expect(logged).toHaveLength(1);
    expect(logged[0]).toContain(
      "/api/quarantine?suite=e2e&repo=metabase/metabase → 502",
    );
    expect(logged[0]).not.toContain("ci-conductor.example");
  });

  it("returns the list", async () => {
    respondWith(okList([quarantined("a")]));

    expect(await fetchList()).toEqual(list([quarantined("a")]));
  });

  it("returns the suite-level rules alongside the tests", async () => {
    respondWith(okList([quarantined("a")], ["athena", "{be,fe}-*"]));

    expect(await fetchList()).toEqual(
      list([quarantined("a")], ["athena", "{be,fe}-*"]),
    );
  });

  it("defaults both keys to empty when the response omits them", async () => {
    respondWith(new Response(JSON.stringify({ count: 0 }), { status: 200 }));

    expect(await fetchList()).toEqual(list([]));
  });

  it("returns null when the final response is not ok", async () => {
    respondWith(status(503));

    expect(await fetchList()).toBeNull();
  });

  it("returns null for a 4xx", async () => {
    respondWith(status(401));

    expect(await fetchList()).toBeNull();
  });

  it("returns null instead of throwing when every attempt failed", async () => {
    respondWith(new Error("The socket connection was closed unexpectedly"));

    expect(await fetchList()).toBeNull();
  });

  it("returns null instead of throwing when the body is not JSON", async () => {
    respondWith(new Response("<html>", { status: 200 }));

    expect(await fetchList()).toBeNull();
  });
});

describe("checkQuarantineGate", () => {
  const failure: FailedTest = {
    test_name: "renders",
    test_path: "Suite",
    file_path: "foo.spec.ts",
  };

  // Capture the gate's log lines so we can assert on the printed verdict.
  async function runCapturingLogs(
    opts: Parameters<typeof checkQuarantineGate>[0],
  ): Promise<{ result: GateResult; verdict: string | undefined }> {
    const lines: string[] = [];
    const original = console.log;
    console.log = (...args: unknown[]) => {
      lines.push(args.map(String).join(" "));
    };
    try {
      const result = await checkQuarantineGate(opts);
      return { result, verdict: lines.find((l) => l.includes("VERDICT:")) };
    } finally {
      console.log = original;
    }
  }

  it("fails when the test step failed with no failing tests", async () => {
    const { result, verdict } = await runCapturingLogs({
      suite: "e2e",
      failures: [],
      baseUrl: undefined,
      secret: undefined,
      dryRun: false,
    });
    expect(result).toEqual({
      shouldFail: true,
      enforced: true,
      reason: "the test step failed with no failing tests to check",
    });
    expect(verdict).toContain("VERDICT: FAIL");
  });

  it("reports COULD NOT CHECK — not FAIL — when the base URL is unset", async () => {
    const { result, verdict } = await runCapturingLogs({
      suite: "e2e",
      failures: [failure],
      baseUrl: undefined,
      secret: undefined,
      dryRun: true,
    });
    expect(result.reason).toBe("could not fetch the quarantine list");
    expect(verdict).toContain("COULD NOT CHECK");
    expect(verdict).not.toContain("FAIL");
  });

  it("fails closed but stays unenforced under dry run when it can't check", async () => {
    const { result } = await runCapturingLogs({
      suite: "e2e",
      failures: [failure],
      baseUrl: undefined,
      secret: undefined,
      dryRun: true,
    });
    expect(result.shouldFail).toBe(true);
    expect(result.enforced).toBe(false);
  });

  it("fails the job when the list request fails and there are failures to gate", async () => {
    const originalFetch = globalThis.fetch;
    // A 401 fails on the first attempt, so the gate's retry backoff never sleeps.
    globalThis.fetch = (async () =>
      new Response("", { status: 401 })) as unknown as typeof fetch;
    try {
      const { result, verdict } = await runCapturingLogs({
        suite: "e2e",
        failures: [failure],
        baseUrl: "https://ci-conductor.example",
        secret: "shh",
        dryRun: false,
      });
      expect(result).toEqual({
        shouldFail: true,
        enforced: true,
        reason: "could not fetch the quarantine list",
      });
      expect(verdict).toContain("COULD NOT CHECK");
    } finally {
      globalThis.fetch = originalFetch;
    }
  });

  it("fails closed AND enforces when it can't check outside dry run", async () => {
    const { result } = await runCapturingLogs({
      suite: "e2e",
      failures: [failure],
      baseUrl: undefined,
      secret: undefined,
      dryRun: false,
    });
    expect(result.shouldFail).toBe(true);
    expect(result.enforced).toBe(true);
  });

  /** Serve one `/api/quarantine` body for the duration of `run`. */
  async function withList<T>(
    body: { tests?: QuarantineEntry[]; suites?: string[] },
    run: () => Promise<T>,
  ): Promise<T> {
    const originalFetch = globalThis.fetch;
    globalThis.fetch = (async () =>
      new Response(JSON.stringify(body), {
        status: 200,
      })) as unknown as typeof fetch;
    try {
      return await run();
    } finally {
      globalThis.fetch = originalFetch;
    }
  }

  const gate = (suite: string) =>
    runCapturingLogs({
      suite,
      failures: [failure],
      baseUrl: "https://ci-conductor.example",
      secret: "shh",
      dryRun: false,
    });

  it("passes an unquarantined failure when a suite rule covers the suite", async () => {
    const { result, verdict } = await withList(
      { tests: [], suites: ["athena"] },
      () => gate("be-tests-athena-ee"),
    );

    expect(result).toEqual({
      shouldFail: false,
      enforced: false,
      reason: 'suite "be-tests-athena-ee" is quarantined by the rule "athena"',
    });
    expect(verdict).toContain("PASS");
  });

  it("still gates test by test when no suite rule matches", async () => {
    const { result } = await withList({ tests: [], suites: ["athena"] }, () =>
      gate("fe-tests-unit"),
    );

    expect(result).toEqual({
      shouldFail: true,
      enforced: true,
      reason: "1 of 1 failure(s) are NOT quarantined",
    });
  });

  it("gates as before against a server that serves no suite rules", async () => {
    const { result } = await withList({ tests: [] }, () => gate("e2e"));

    expect(result.shouldFail).toBe(true);
  });

  it("writes structured quarantine reports for enforcing, dry-run, suite-glob, and inconclusive branches without altering exitCode", async () => {
    const dir = mkdtempSync(join(tmpdir(), "quarantine-report-"));
    const originalExitCode = process.exitCode;
    const originalLog = console.log;
    const originalError = console.error;
    console.log = () => {};
    console.error = () => {};
    try {
      const readReport = (name: string): QuarantineReport =>
        JSON.parse(readFileSync(join(dir, name), "utf8"));

      // 1. Enforcing mixed per-ID quarantined and unquarantined
      process.exitCode = 0;
      await withList(
        {
          tests: [quarantined("a", "metabase.a-test", "")],
          suites: [],
        },
        () =>
          applyQuarantineGate({
            suite: "be-tests-mysql-9-ee",
            failures: [
              failed("a", "metabase.a-test", ""),
              failed("b", "metabase.b-test", ""),
            ],
            baseUrl: "https://ci-conductor.example",
            secret: "shh",
            dryRun: false,
            reportPath: join(dir, "enforcing.json"),
          }),
      );
      expect(process.exitCode).toBe(1);
      expect(readReport("enforcing.json")).toEqual({
        schema: 1,
        status: "evaluated",
        suite: "be-tests-mysql-9-ee",
        configured_enforce: true,
        dry_run: false,
        should_fail: true,
        enforced: true,
        inconclusive: false,
        reason: "1 of 2 failure(s) are NOT quarantined",
        suite_exempt_glob: null,
        quarantined: [
          { file_path: "", test_path: "metabase.a-test", test_name: "a" },
        ],
        unquarantined: [
          { file_path: "", test_path: "metabase.b-test", test_name: "b" },
        ],
      });

      // 2. Dry-run failure preserves configured_enforce=false, should_fail=true, enforced=false
      process.exitCode = 0;
      await withList({ tests: [], suites: [] }, () =>
        applyQuarantineGate({
          suite: "be-tests-java-25-ee",
          failures: [failed("b", "metabase.b-test", "")],
          baseUrl: "https://ci-conductor.example",
          secret: "shh",
          dryRun: true,
          reportPath: join(dir, "dry-run.json"),
        }),
      );
      expect(process.exitCode).toBe(0);
      expect(readReport("dry-run.json")).toMatchObject({
        configured_enforce: false,
        dry_run: true,
        should_fail: true,
        enforced: false,
        inconclusive: false,
      });

      // 3. Suite-level glob exemption
      process.exitCode = 0;
      await withList({ tests: [], suites: ["mysql-9"] }, () =>
        applyQuarantineGate({
          suite: "be-tests-mysql-9-ee",
          failures: [failed("b", "metabase.b-test", "")],
          baseUrl: "https://ci-conductor.example",
          secret: "shh",
          dryRun: false,
          reportPath: join(dir, "suite-glob.json"),
        }),
      );
      expect(process.exitCode).toBe(0);
      expect(readReport("suite-glob.json")).toMatchObject({
        should_fail: false,
        enforced: false,
        inconclusive: false,
        suite_exempt_glob: "mysql-9",
      });

      // 4. Inconclusive (missing baseUrl)
      process.exitCode = 0;
      await applyQuarantineGate({
        suite: "be-tests-mysql-9-ee",
        failures: [failed("b", "metabase.b-test", "")],
        baseUrl: undefined,
        secret: undefined,
        dryRun: false,
        reportPath: join(dir, "inconclusive.json"),
      });
      expect(process.exitCode).toBe(1);
      expect(readReport("inconclusive.json")).toMatchObject({
        configured_enforce: true,
        should_fail: true,
        enforced: true,
        inconclusive: true,
        unquarantined: [
          { file_path: "", test_path: "metabase.b-test", test_name: "b" },
        ],
      });

      // 5. Unwritable report path does not throw or alter exitCode
      const blocker = join(dir, "not-a-dir");
      writeFileSync(blocker, "x");
      process.exitCode = 0;
      await withList({ tests: [], suites: ["mysql-9"] }, () =>
        applyQuarantineGate({
          suite: "be-tests-mysql-9-ee",
          failures: [failed("b", "metabase.b-test", "")],
          baseUrl: "https://ci-conductor.example",
          secret: "shh",
          dryRun: false,
          reportPath: join(blocker, "child", "report.json"),
        }),
      );
      expect(process.exitCode).toBe(0);
    } finally {
      console.log = originalLog;
      console.error = originalError;
      process.exitCode = originalExitCode;
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
