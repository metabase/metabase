#!/usr/bin/env bun

import {
  appendFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  writeFileSync,
} from "node:fs";
import { basename, join } from "node:path";
import { gzipSync } from "node:zlib";

export type TestcaseOutcome =
  | "pass"
  | "fail"
  | "error"
  | "fail+error"
  | "skipped";

export type ParsedTestcase = {
  id: string;
  classname: string;
  name: string;
  assertions: number;
  failure_count: number;
  error_count: number;
  outcome: TestcaseOutcome;
};

export type ParsedVarlessError = {
  file: string;
  name: string;
  failure_count: number;
  error_count: number;
};

export type HawkSummary = {
  test: number;
  pass: number;
  fail: number;
  error: number;
};

export type DiscoveryHeader = {
  schema: number;
  configuration?: Record<string, unknown>;
  discovered_count: number;
  unique_count?: number;
};

export type QuarantineVerdict = {
  schema: number;
  status: "evaluated" | "incomplete-run";
  suite: string;
  configured_enforce: boolean;
  dry_run: boolean;
  should_fail: boolean;
  enforced: boolean;
  inconclusive: boolean;
  reason: string;
  suite_exempt_glob: string | null;
  quarantined: {
    file_path: string | null;
    test_path: string | null;
    test_name: string;
  }[];
  unquarantined: {
    file_path: string | null;
    test_path: string | null;
    test_name: string;
  }[];
};

export type ShardEvidenceBundle = {
  schema: 1;
  identity: {
    repository: string;
    run_id: string;
    attempt: number;
    base: string;
    tested: string;
    job_id: string;
    job_name: string;
    suite: "backend" | "app-db";
    version: string;
    shard: string;
    shard_slug: string;
    test_suite: string;
  };
  configuration: Record<string, unknown> | null;
  raw_test_outcome: string;
  incomplete: boolean;
  configured_enforce_quarantine: boolean;
  integrity_ok: boolean;
  unknown_reasons: string[];
  discovery: {
    ok: boolean;
    discovered_count: number;
    unique_count: number;
    discovery_write_ms: number | null;
    ordered_ids: string[];
  };
  hawk_summary: HawkSummary | null;
  junit: {
    ok: boolean;
    xml_file_count: number;
    executed_var_count: number;
    pass_assertions: number;
    failure_elements: number;
    error_elements: number;
    failing_var_testcases: ParsedTestcase[];
    executed_testcases: {
      id: string;
      classname: string;
      name: string;
      assertions: number;
      failure_count: number;
      error_count: number;
      outcome: TestcaseOutcome;
    }[];
    varless_errors: ParsedVarlessError[];
    unattributed_missing_executions_count: number;
    unattributed_missing_executions: string[];
  };
  quarantine: {
    status: "not-run" | "evaluated" | "incomplete-run" | "unknown";
    verdict: QuarantineVerdict | null;
  };
  timings_ms: {
    discovery_write_ms: number | null;
    bun_setup_ms: number;
    parse_ms: number;
    total_collect_ms?: number | null;
  };
};

export function slugifyShard(name: string): string {
  return (
    name
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, "-")
      .replace(/^-+|-+$/g, "") || "shard"
  );
}

function readOwnProp(obj: unknown, key: string): unknown {
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
    return undefined;
  }
  const entry = Object.entries(obj).find(([k]) => k === key);
  return entry ? entry[1] : undefined;
}

function isNonNegativeInt(value: unknown): value is number {
  return typeof value === "number" && Number.isInteger(value) && value >= 0;
}

function decodeXmlEntities(value: string): string {
  return value
    .replace(/&#x([0-9a-fA-F]+);/g, (_, hex: string) =>
      String.fromCodePoint(parseInt(hex, 16)),
    )
    .replace(/&#([0-9]+);/g, (_, dec: string) =>
      String.fromCodePoint(parseInt(dec, 10)),
    )
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&amp;/g, "&");
}

function readAttr(attrs: string, name: string): string | undefined {
  const doubleQuoted = attrs.match(
    new RegExp(`(?:^|\\s)${name}\\s*=\\s*"([^"]*)"`),
  );
  if (doubleQuoted) {
    return decodeXmlEntities(doubleQuoted[1]);
  }
  const singleQuoted = attrs.match(
    new RegExp(`(?:^|\\s)${name}\\s*=\\s*'([^']*)'`),
  );
  if (singleQuoted) {
    return decodeXmlEntities(singleQuoted[1]);
  }
  return undefined;
}

export function parseDiscoveryFile(content: string): {
  ok: boolean;
  header: DiscoveryHeader | null;
  ids: string[];
  uniqueCount: number;
  error?: string;
} {
  const rawLines = content.replace(/\r\n/g, "\n").split("\n");
  while (rawLines.length > 0 && rawLines[rawLines.length - 1] === "") {
    rawLines.pop();
  }
  if (rawLines.length === 0) {
    return {
      ok: false,
      header: null,
      ids: [],
      uniqueCount: 0,
      error: "discovery-empty",
    };
  }
  let header: DiscoveryHeader;
  try {
    // Validated immediately below for schema and discovered_count fields.
    header = JSON.parse(rawLines[0]) as DiscoveryHeader;
  } catch {
    return {
      ok: false,
      header: null,
      ids: [],
      uniqueCount: 0,
      error: "discovery-invalid-header",
    };
  }
  if (
    !header ||
    typeof header !== "object" ||
    header.schema !== 1 ||
    !isNonNegativeInt(header.discovered_count)
  ) {
    return {
      ok: false,
      header: null,
      ids: [],
      uniqueCount: 0,
      error: "discovery-invalid-header-schema",
    };
  }
  if (
    !header.configuration ||
    typeof header.configuration !== "object" ||
    Array.isArray(header.configuration) ||
    header.configuration.only === undefined
  ) {
    return {
      ok: false,
      header,
      ids: [],
      uniqueCount: 0,
      error: "discovery-missing-configuration",
    };
  }
  const ids = rawLines.slice(1);
  if (ids.some((id) => !id || !id.includes("/"))) {
    return {
      ok: false,
      header,
      ids,
      uniqueCount: new Set(ids).size,
      error: "discovery-malformed-id",
    };
  }
  if (ids.length !== header.discovered_count) {
    return {
      ok: false,
      header,
      ids,
      uniqueCount: new Set(ids).size,
      error: `discovery-count-mismatch:${ids.length}!=${header.discovered_count}`,
    };
  }
  const uniqueCount = new Set(ids).size;
  if (uniqueCount !== ids.length) {
    return {
      ok: false,
      header,
      ids,
      uniqueCount,
      error: `discovery-duplicate-ids:${uniqueCount}!=${ids.length}`,
    };
  }
  return { ok: true, header, ids, uniqueCount };
}

export function parseHawkJunitXml(
  xml: string,
  filename: string,
): {
  ok: boolean;
  testcases: ParsedTestcase[];
  varlessErrors: ParsedVarlessError[];
  error?: string;
} {
  const trimmed = xml.trim();
  if (!trimmed) {
    return { ok: false, testcases: [], varlessErrors: [], error: "empty-xml" };
  }
  const ATTRS = `(?:[^>"']|"[^"]*"|'[^']*')*`;
  const hasRootSuite = new RegExp(
    `<testsuite\\b${ATTRS}(?:/>|>[\\s\\S]*</testsuite>)`,
  ).test(trimmed);
  if (!hasRootSuite) {
    return {
      ok: false,
      testcases: [],
      varlessErrors: [],
      error: "incomplete-testsuite-xml",
    };
  }

  // Strip CDATA sections before counting structural tags so stack traces containing XML text cannot confuse parsing.
  const withoutCdata = trimmed.replace(/<!\[CDATA\[[\s\S]*?\]\]>/g, "");
  const openCount = (withoutCdata.match(/<testcase\b/g) ?? []).length;
  const testcaseRe = new RegExp(
    `<testcase\\b(${ATTRS}?)(?:/>|>([\\s\\S]*?)</testcase>)`,
    "g",
  );
  const failureRe = new RegExp(
    `<failure\\b(${ATTRS}?)(?:/>|>[\\s\\S]*?</failure>)`,
    "g",
  );
  const errorRe = new RegExp(
    `<error\\b(${ATTRS}?)(?:/>|>[\\s\\S]*?</error>)`,
    "g",
  );
  const skippedRe = /<skipped\b/;

  const testcases: ParsedTestcase[] = [];
  const varlessErrors: ParsedVarlessError[] = [];
  let matchedCount = 0;

  for (const match of withoutCdata.matchAll(testcaseRe)) {
    matchedCount += 1;
    const attrs = match[1] ?? "";
    const inner = match[2] ?? "";
    const name = (readAttr(attrs, "name") ?? "").trim();
    if (!name) {
      return {
        ok: false,
        testcases: [],
        varlessErrors: [],
        error: "testcase-missing-name",
      };
    }
    const classname = (readAttr(attrs, "classname") ?? "").trim();
    const failureCount = [...inner.matchAll(failureRe)].length;
    const errorCount = [...inner.matchAll(errorRe)].length;
    const isSkipped = skippedRe.test(inner);

    if (!classname) {
      varlessErrors.push({
        file: filename,
        name,
        failure_count: failureCount,
        error_count: errorCount,
      });
      continue;
    }

    const assertionsRaw = readAttr(attrs, "assertions");
    const assertions =
      assertionsRaw !== undefined && /^[0-9]+$/.test(assertionsRaw.trim())
        ? Number.parseInt(assertionsRaw.trim(), 10)
        : Number.NaN;
    if (!isNonNegativeInt(assertions)) {
      return {
        ok: false,
        testcases: [],
        varlessErrors: [],
        error: `testcase-invalid-assertions:${classname}/${name}`,
      };
    }

    let outcome: TestcaseOutcome = "pass";
    if (failureCount > 0 && errorCount > 0) {
      outcome = "fail+error";
    } else if (errorCount > 0) {
      outcome = "error";
    } else if (failureCount > 0) {
      outcome = "fail";
    } else if (isSkipped) {
      outcome = "skipped";
    }

    testcases.push({
      id: `${classname}/${name}`,
      classname,
      name,
      assertions,
      failure_count: failureCount,
      error_count: errorCount,
      outcome,
    });
  }

  if (matchedCount !== openCount) {
    return {
      ok: false,
      testcases: [],
      varlessErrors: [],
      error: `truncated-testcase-xml:${matchedCount}!=${openCount}`,
    };
  }

  return { ok: true, testcases, varlessErrors };
}

function findFilesRecursive(dir: string): string[] {
  if (!existsSync(dir)) {
    return [];
  }
  const results: string[] = [];
  const walk = (current: string, prefix: string): void => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
      const full = join(current, entry.name);
      if (entry.isDirectory()) {
        walk(full, rel);
      } else if (entry.isFile()) {
        results.push(rel);
      }
    }
  };
  walk(dir, "");
  return results.sort();
}

function parseHawkSummaryFile(path: string): HawkSummary | null {
  try {
    // Checked immediately below for non-negative integer test/pass/fail/error fields.
    const parsed = JSON.parse(readFileSync(path, "utf8")) as Record<
      string,
      unknown
    >;
    if (
      parsed &&
      typeof parsed === "object" &&
      isNonNegativeInt(parsed.test) &&
      isNonNegativeInt(parsed.pass) &&
      isNonNegativeInt(parsed.fail) &&
      isNonNegativeInt(parsed.error)
    ) {
      return {
        test: parsed.test,
        pass: parsed.pass,
        fail: parsed.fail,
        error: parsed.error,
      };
    }
    return null;
  } catch {
    return null;
  }
}

function parseQuarantineVerdictFile(path: string): QuarantineVerdict | null {
  try {
    // Validated immediately below against schema and required boolean/array fields.
    const parsed = JSON.parse(readFileSync(path, "utf8")) as QuarantineVerdict;
    if (
      parsed &&
      typeof parsed === "object" &&
      parsed.schema === 1 &&
      (parsed.status === "evaluated" || parsed.status === "incomplete-run") &&
      typeof parsed.suite === "string" &&
      typeof parsed.configured_enforce === "boolean" &&
      typeof parsed.dry_run === "boolean" &&
      typeof parsed.should_fail === "boolean" &&
      typeof parsed.enforced === "boolean" &&
      typeof parsed.inconclusive === "boolean" &&
      Array.isArray(parsed.quarantined) &&
      Array.isArray(parsed.unquarantined)
    ) {
      return parsed;
    }
    return null;
  } catch {
    return null;
  }
}

export type CollectOptions = {
  junitDir: string;
  discoveryPath: string;
  quarantineReportPath?: string;
  repository: string;
  runId: string;
  attempt: number;
  base: string;
  tested: string;
  jobId: string;
  jobName: string;
  suite: "backend" | "app-db";
  version: string;
  shard: string;
  testSuite: string;
  rawTestOutcome: string;
  incomplete: boolean;
  configuredEnforceQuarantine: boolean;
  bunSetupMs?: number;
};

export function collectShardEvidence(
  opts: CollectOptions,
): ShardEvidenceBundle {
  const startedMs = Date.now();
  const unknownReasons: string[] = [];

  if (opts.rawTestOutcome !== "success" && opts.rawTestOutcome !== "failure") {
    unknownReasons.push(
      `non-terminal-test-outcome:${opts.rawTestOutcome || "empty"}`,
    );
  }
  if (opts.incomplete) {
    unknownReasons.push("incomplete-test-run");
  }

  // 1. Discovery manifest
  let discoveryOk = false;
  let discoveredIds: string[] = [];
  let uniqueCount = 0;
  let configuration: Record<string, unknown> | null = null;
  let discoveryWriteMs: number | null = null;
  if (!opts.discoveryPath || !existsSync(opts.discoveryPath)) {
    unknownReasons.push("missing-discovery-manifest");
  } else {
    try {
      const parsed = parseDiscoveryFile(
        readFileSync(opts.discoveryPath, "utf8"),
      );
      if (parsed.ok && parsed.header) {
        discoveryOk = true;
        discoveredIds = parsed.ids;
        uniqueCount = parsed.uniqueCount;
        configuration = parsed.header.configuration ?? null;
      } else {
        unknownReasons.push(parsed.error ?? "discovery-invalid");
      }
      const timingPath = `${opts.discoveryPath}.timing.json`;
      if (existsSync(timingPath)) {
        const timingRaw: unknown = JSON.parse(readFileSync(timingPath, "utf8"));
        const val = readOwnProp(timingRaw, "discovery_write_ms");
        if (isNonNegativeInt(val)) {
          discoveryWriteMs = val;
        }
      }
    } catch {
      unknownReasons.push("discovery-read-error");
    }
  }

  // 2. Single-JVM Hawk summary & JUnit XML files
  const allJunitFiles = findFilesRecursive(opts.junitDir);
  const summaryRelPaths = allJunitFiles.filter(
    (rel) => basename(rel) === "mb_hawk_summary.json",
  );
  let hawkSummary: HawkSummary | null = null;
  if (summaryRelPaths.length === 0) {
    unknownReasons.push("missing-hawk-summary");
  } else if (
    summaryRelPaths.length > 1 ||
    summaryRelPaths[0] !== "mb_hawk_summary.json"
  ) {
    unknownReasons.push(
      `unexpected-hawk-summaries:${summaryRelPaths.join(",")}`,
    );
  } else {
    hawkSummary = parseHawkSummaryFile(
      join(opts.junitDir, "mb_hawk_summary.json"),
    );
    if (!hawkSummary) {
      unknownReasons.push("invalid-hawk-summary");
    }
  }

  const xmlRelPaths = allJunitFiles.filter((rel) => rel.endsWith(".xml"));
  const nestedXml = xmlRelPaths.filter((rel) => rel.includes("/"));
  if (nestedXml.length > 0) {
    unknownReasons.push(`unexpected-nested-junit-xml:${nestedXml[0]}`);
  }

  let junitOk = nestedXml.length === 0;
  const executedTestcases: ParsedTestcase[] = [];
  const varlessErrors: ParsedVarlessError[] = [];
  const seenExecutedIds = new Set<string>();
  let duplicateExecutedId = false;

  for (const rel of xmlRelPaths) {
    if (rel.includes("/")) {
      continue;
    }
    try {
      const parsed = parseHawkJunitXml(
        readFileSync(join(opts.junitDir, rel), "utf8"),
        rel,
      );
      if (!parsed.ok) {
        junitOk = false;
        unknownReasons.push(`invalid-junit-xml:${rel}:${parsed.error}`);
        continue;
      }
      for (const tc of parsed.testcases) {
        if (seenExecutedIds.has(tc.id)) {
          duplicateExecutedId = true;
        }
        seenExecutedIds.add(tc.id);
        executedTestcases.push(tc);
      }
      for (const ve of parsed.varlessErrors) {
        varlessErrors.push(ve);
      }
    } catch {
      junitOk = false;
      unknownReasons.push(`unreadable-junit-xml:${rel}`);
    }
  }

  if (duplicateExecutedId) {
    junitOk = false;
    unknownReasons.push("duplicate-junit-testcase-id");
  }

  let passAssertions = 0;
  let failureElements = 0;
  let errorElements = 0;
  let negativePassDetected = false;
  for (const tc of executedTestcases) {
    const tcPass = tc.assertions - tc.failure_count - tc.error_count;
    if (tcPass < 0) {
      negativePassDetected = true;
    }
    passAssertions += tcPass;
    failureElements += tc.failure_count;
    errorElements += tc.error_count;
  }
  for (const ve of varlessErrors) {
    failureElements += ve.failure_count;
    errorElements += ve.error_count;
  }
  if (negativePassDetected) {
    junitOk = false;
    unknownReasons.push("negative-testcase-pass-assertions");
  }

  // Exact 4-way Hawk 1.0.20 counter reconciliation
  if (hawkSummary && junitOk) {
    if (executedTestcases.length !== hawkSummary.test) {
      junitOk = false;
      unknownReasons.push(
        `hawk-test-count-mismatch:${executedTestcases.length}!=${hawkSummary.test}`,
      );
    }
    if (passAssertions !== hawkSummary.pass) {
      junitOk = false;
      unknownReasons.push(
        `hawk-pass-count-mismatch:${passAssertions}!=${hawkSummary.pass}`,
      );
    }
    if (failureElements !== hawkSummary.fail) {
      junitOk = false;
      unknownReasons.push(
        `hawk-fail-count-mismatch:${failureElements}!=${hawkSummary.fail}`,
      );
    }
    if (errorElements !== hawkSummary.error) {
      junitOk = false;
      unknownReasons.push(
        `hawk-error-count-mismatch:${errorElements}!=${hawkSummary.error}`,
      );
    }
  }

  // Containment check: every executed var testcase must appear in discovery
  let unattributedMissing: string[] = [];
  if (discoveryOk) {
    const discoveredSet = new Set(discoveredIds);
    const missingFromDiscovery = executedTestcases.filter(
      (tc) => !discoveredSet.has(tc.id),
    );
    if (missingFromDiscovery.length > 0) {
      unknownReasons.push(
        `executed-id-not-in-discovery:${missingFromDiscovery[0].id}`,
      );
    }
    unattributedMissing = discoveredIds.filter(
      (id) => !seenExecutedIds.has(id),
    );
  }

  // 3. Quarantine verdict
  let quarantineStatus: "not-run" | "evaluated" | "incomplete-run" | "unknown" =
    "not-run";
  let quarantineVerdict: QuarantineVerdict | null = null;
  if (opts.rawTestOutcome === "failure") {
    if (opts.quarantineReportPath && existsSync(opts.quarantineReportPath)) {
      const parsed = parseQuarantineVerdictFile(opts.quarantineReportPath);
      if (parsed) {
        quarantineVerdict = parsed;
        quarantineStatus = parsed.status;
      } else {
        quarantineStatus = "unknown";
      }
    } else {
      quarantineStatus = "unknown";
    }
  } else if (opts.rawTestOutcome !== "success") {
    quarantineStatus = "unknown";
  }

  const failingVarTestcases = executedTestcases.filter(
    (tc) => tc.failure_count > 0 || tc.error_count > 0,
  );
  const parseMs = Math.max(0, Date.now() - startedMs);

  return {
    schema: 1,
    identity: {
      repository: opts.repository,
      run_id: opts.runId,
      attempt: opts.attempt,
      base: opts.base,
      tested: opts.tested,
      job_id: opts.jobId,
      job_name: opts.jobName,
      suite: opts.suite,
      version: opts.version,
      shard: opts.shard,
      shard_slug: slugifyShard(opts.shard),
      test_suite: opts.testSuite,
    },
    configuration,
    raw_test_outcome: opts.rawTestOutcome,
    incomplete: opts.incomplete,
    configured_enforce_quarantine: opts.configuredEnforceQuarantine,
    integrity_ok: unknownReasons.length === 0,
    unknown_reasons: unknownReasons,
    discovery: {
      ok: discoveryOk,
      discovered_count: discoveredIds.length,
      unique_count: uniqueCount,
      discovery_write_ms: discoveryWriteMs,
      ordered_ids: discoveredIds,
    },
    hawk_summary: hawkSummary,
    junit: {
      ok: junitOk,
      xml_file_count: xmlRelPaths.length,
      executed_var_count: executedTestcases.length,
      pass_assertions: passAssertions,
      failure_elements: failureElements,
      error_elements: errorElements,
      failing_var_testcases: failingVarTestcases,
      executed_testcases: executedTestcases,
      varless_errors: varlessErrors,
      unattributed_missing_executions_count: unattributedMissing.length,
      unattributed_missing_executions: unattributedMissing,
    },
    quarantine: {
      status: quarantineStatus,
      verdict: quarantineVerdict,
    },
    timings_ms: {
      discovery_write_ms: discoveryWriteMs,
      bun_setup_ms: opts.bunSetupMs ?? 0,
      parse_ms: parseMs,
    },
  };
}

function main(): void {
  const cliStartMs = Date.now();
  const env = process.env;
  const bunSetupStartMs = Number.parseInt(
    env.BACKEND_SHADOW_BUN_SETUP_START_MS || "0",
    10,
  );
  const bunSetupMs =
    bunSetupStartMs > 0 ? Math.max(0, cliStartMs - bunSetupStartMs) : 0;

  const suite = env.BACKEND_SHADOW_SUITE === "app-db" ? "app-db" : "backend";
  const shard = env.BACKEND_SHADOW_SHARD || "";
  const bundle = collectShardEvidence({
    junitDir: env.JUNIT_DIR || "target/junit",
    discoveryPath: env.BACKEND_SHADOW_DISCOVERY_OUT || "",
    quarantineReportPath: env.CI_CONDUCTOR_QUARANTINE_REPORT_PATH || "",
    repository: env.GITHUB_REPOSITORY || "",
    runId: env.GITHUB_RUN_ID || "",
    attempt: Number.parseInt(env.GITHUB_RUN_ATTEMPT || "1", 10) || 1,
    base: env.BACKEND_SHADOW_BASE || "",
    tested: env.GITHUB_SHA || "",
    jobId: env.JOB_ID || "",
    jobName: env.BACKEND_SHADOW_JOB_NAME || "",
    suite,
    version: env.BACKEND_SHADOW_VERSION || "",
    shard,
    testSuite: env.BACKEND_SHADOW_TEST_SUITE || "",
    rawTestOutcome: env.BACKEND_SHADOW_TEST_OUTCOME || "",
    incomplete: env.BACKEND_SHADOW_INCOMPLETE === "true",
    configuredEnforceQuarantine:
      env.BACKEND_SHADOW_ENFORCE_QUARANTINE === "true",
    bunSetupMs,
  });

  const outDir =
    env.BACKEND_SHADOW_BUNDLE_DIR ||
    join(env.RUNNER_TEMP || "/tmp", "backend-shadow-bundle");
  mkdirSync(outDir, { recursive: true });
  const bundlePath = join(outDir, "shard-evidence.json.gz");
  writeFileSync(
    bundlePath,
    gzipSync(Buffer.from(JSON.stringify(bundle), "utf8")),
  );
  const totalCollectMs = Math.max(0, Date.now() - cliStartMs);
  writeFileSync(
    join(outDir, "collect-timing.json"),
    `${JSON.stringify({
      discovery_write_ms: bundle.timings_ms.discovery_write_ms,
      bun_setup_ms: bundle.timings_ms.bun_setup_ms,
      parse_ms: bundle.timings_ms.parse_ms,
      total_collect_ms: totalCollectMs,
    })}\n`,
  );

  if (env.GITHUB_OUTPUT) {
    appendFileSync(
      env.GITHUB_OUTPUT,
      `bundle=${outDir}\nshard-slug=${bundle.identity.shard_slug}\n`,
    );
  }

  console.log(
    JSON.stringify({
      event: "backend-shadow-shard",
      suite: bundle.identity.suite,
      version: bundle.identity.version,
      shard: bundle.identity.shard,
      raw_test_outcome: bundle.raw_test_outcome,
      integrity_ok: bundle.integrity_ok,
      discovered: bundle.discovery.discovered_count,
      executed: bundle.junit.executed_var_count,
      failing_vars: bundle.junit.failing_var_testcases.length,
      varless_errors: bundle.junit.varless_errors.length,
      quarantine: bundle.quarantine.status,
      discovery_write_ms: bundle.timings_ms.discovery_write_ms,
      bun_setup_ms: bundle.timings_ms.bun_setup_ms,
      parse_ms: bundle.timings_ms.parse_ms,
      total_collect_ms: totalCollectMs,
      unknown_reasons: bundle.unknown_reasons.slice(0, 5),
    }),
  );
}

// Bun sets import.meta.main at runtime; @types/node omits it.
if ((import.meta as ImportMeta & { main?: boolean }).main) {
  main();
}
