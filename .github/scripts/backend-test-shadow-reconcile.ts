#!/usr/bin/env bun

import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import {
  appendFileSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { gunzipSync, gzipSync } from "node:zlib";

import type {
  ParsedTestcase,
  ParsedVarlessError,
  ShardEvidenceBundle,
} from "./backend-test-shadow-collect.ts";

type EdnValue =
  | null
  | boolean
  | number
  | string
  | { kind: "keyword"; name: string }
  | { kind: "symbol"; name: string }
  | EdnValue[]
  | { kind: "set"; items: EdnValue[] }
  | Map<string, EdnValue>;

function ednKeyString(val: EdnValue): string {
  if (val === null) {
    return "nil";
  }
  if (typeof val === "object" && "kind" in val) {
    if (val.kind === "keyword") {
      return `:${val.name}`;
    }
    if (val.kind === "symbol") {
      return val.name;
    }
  }
  return String(val);
}

const EDN_WS = " \t\n\r,";
const EDN_DELIMS = ' \t\n\r,;"()[]{}';

export function parseEdn(input: string): EdnValue {
  let i = 0;
  const len = input.length;

  const skipWs = (): void => {
    while (i < len) {
      const ch = input[i];
      if (EDN_WS.includes(ch)) {
        i += 1;
      } else if (ch === ";") {
        while (i < len && input[i] !== "\n") {
          i += 1;
        }
      } else {
        break;
      }
    }
  };

  const readString = (): string => {
    i += 1;
    let out = "";
    const escapes: Record<string, string> = {
      n: "\n",
      r: "\r",
      t: "\t",
      '"': '"',
      "\\": "\\",
    };
    while (i < len) {
      const ch = input[i];
      if (ch === '"') {
        i += 1;
        return out;
      }
      if (ch === "\\") {
        i += 1;
        if (i >= len) {
          throw new Error("Unterminated escape in EDN string");
        }
        const esc = input[i];
        i += 1;
        if (esc === "u") {
          const hex = input.slice(i, i + 4);
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) {
            throw new Error(`Invalid unicode escape in EDN string: \\u${hex}`);
          }
          out += String.fromCodePoint(parseInt(hex, 16));
          i += 4;
        } else {
          out += escapes[esc] ?? esc;
        }
      } else {
        out += ch;
        i += 1;
      }
    }
    throw new Error("Unterminated EDN string");
  };

  const readToken = (): string => {
    const start = i;
    while (i < len && !EDN_DELIMS.includes(input[i])) {
      i += 1;
    }
    return input.slice(start, i);
  };

  const parseValue = (): EdnValue => {
    skipWs();
    if (i >= len) {
      throw new Error("Unexpected end of EDN input");
    }
    const ch = input[i];
    if (ch === '"') {
      return readString();
    }
    if (ch === "[" || ch === "(") {
      const close = ch === "[" ? "]" : ")";
      i += 1;
      const items: EdnValue[] = [];
      while (true) {
        skipWs();
        if (i >= len) {
          throw new Error(`Unterminated EDN ${close}`);
        }
        if (input[i] === close) {
          i += 1;
          return items;
        }
        items.push(parseValue());
      }
    }
    if (ch === "{") {
      i += 1;
      const map = new Map<string, EdnValue>();
      while (true) {
        skipWs();
        if (i >= len) {
          throw new Error("Unterminated EDN map");
        }
        if (input[i] === "}") {
          i += 1;
          return map;
        }
        const key = parseValue();
        const val = parseValue();
        map.set(ednKeyString(key), val);
      }
    }
    if (ch === "#") {
      i += 1;
      if (i < len && input[i] === "{") {
        i += 1;
        const items: EdnValue[] = [];
        while (true) {
          skipWs();
          if (i >= len) {
            throw new Error("Unterminated EDN set");
          }
          if (input[i] === "}") {
            i += 1;
            return { kind: "set", items };
          }
          items.push(parseValue());
        }
      }
      if (i < len && input[i] === "_") {
        i += 1;
        parseValue(); // discard form
        return parseValue();
      }
      // Tagged literal (e.g. #inst "..." or #uuid "...")
      readToken();
      return parseValue();
    }
    const token = readToken();
    if (!token) {
      throw new Error(`Unexpected EDN character: ${ch}`);
    }
    if (token === "nil") {
      return null;
    }
    if (token === "true") {
      return true;
    }
    if (token === "false") {
      return false;
    }
    if (token.startsWith(":")) {
      return { kind: "keyword", name: token.slice(1) };
    }
    if (/^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?$/.test(token)) {
      return Number(token);
    }
    return { kind: "symbol", name: token };
  };

  const value = parseValue();
  skipWs();
  if (i !== len) {
    throw new Error(`Extra trailing EDN forms at offset ${i}`);
  }
  return value;
}

// ---------- Types ----------

export type ShadowPlanMeta = {
  schema: number;
  identity: {
    repository: string;
    run_id: string;
    attempt: number;
    base: string;
    tested: string;
  };
  status: string;
  fallback_reason: string | null;
  rejected_sample: string | null;
  plan_sha256: string | null;
  affected_namespaces: string[];
  changes_count: number;
  reasons_count: number;
  timings_ms?: Record<string, number>;
};

export type WorkflowJobRecord = {
  id: number;
  name: string;
  status: string;
  conclusion: string | null;
  started_at?: string | null;
  completed_at?: string | null;
  created_at?: string | null;
};

export type PlanVerificationResult = {
  status:
    | "planned"
    | "fallback"
    | "fast-rejected"
    | "timeout"
    | "transfer-error"
    | "verify-error"
    | "error"
    | "missing-plan"
    | "unknown-invalid-plan";
  affected_namespaces: string[];
  plan_sha256: string | null;
  fallback_reason: string | null;
  errors: string[];
  timings_ms: Record<string, number> | null;
};

export type ReconciledShard = {
  job_id: number;
  job_name: string;
  caller: "backend-tests" | "app-db-tests";
  job_conclusion: string | null;
  shadow_scope: "in-scope" | "out-of-scope" | "skipped";
  out_of_scope_reason: string | null;
  reconciliation_status:
    | "reconciled"
    | "predicted-omission"
    | "plan-not-narrowed"
    | "out-of-scope"
    | "skipped"
    | "unknown"
    | "unknown-unattributed-error";
  unknown_reasons: string[];
  discovered_count: number | null;
  executed_count: number | null;
  predicted_selected_count: number | null;
  unattributed_missing_executions_count: number | null;
  failing_var_count: number;
  predicted_selected_failures: ParsedTestcase[];
  predicted_omissions: ParsedTestcase[];
  unattributed_varless_errors: ParsedVarlessError[];
  quarantine: {
    status: "not-run" | "evaluated" | "incomplete-run" | "unknown";
    raw_test_outcome: string | null;
    configured_enforce: boolean | null;
    dry_run: boolean | null;
    enforced: boolean | null;
    inconclusive: boolean | null;
    suite_exempt_glob: string | null;
    per_id_exemptions: string[];
    unquarantined_failures: string[];
    unquarantined_predicted_omissions: string[] | null;
  };
  timings_ms: {
    discovery_write_ms: number | null;
    bun_setup_ms: number;
    parse_ms: number;
    total_collect_ms?: number | null;
  } | null;
};

export type RunReconciliationReport = {
  schema: 1;
  identity: {
    repository: string;
    run_id: string;
    attempt: number;
    base: string;
    tested: string;
  };
  plan: PlanVerificationResult;
  suite_results: {
    backend_tests_result: string | null;
    app_db_tests_result: string | null;
    be_tests_result_job_conclusion: string | null;
    app_db_tests_result_job_conclusion: string | null;
    non_shard_backend_jobs: { name: string; conclusion: string | null }[];
    app_db_snapshot_drift: boolean;
  };
  summary: {
    expected_in_scope_shards: number;
    reconciled_shards: number;
    predicted_omission_shards: number;
    unknown_shards: number;
    out_of_scope_shards: number;
    skipped_shards: number;
    total_predicted_omissions: number;
    total_unquarantined_predicted_omissions: number | null;
    total_unattributed_varless_errors: number;
    orphan_artifacts: string[];
  };
  shards: ReconciledShard[];
};

// ---------- Pure Job Classification ----------

export function parseSuiteJobName(apiName: string): {
  caller: "backend-tests" | "app-db-tests" | "other";
  localName: string;
  kind:
    | "backend-shard"
    | "backend-result"
    | "backend-non-shard"
    | "app-db-shard"
    | "app-db-result"
    | "infra"
    | "other";
} {
  if (apiName.startsWith("backend-tests / ")) {
    const localName = apiName.slice("backend-tests / ".length);
    if (localName === "be-tests-result") {
      return { caller: "backend-tests", localName, kind: "backend-result" };
    }
    if (/^Java [0-9]+ /.test(localName)) {
      return { caller: "backend-tests", localName, kind: "backend-shard" };
    }
    if (
      localName === "Select runners" ||
      localName === "Decide whether to run" ||
      localName.includes("Select runners") ||
      localName.includes("Decide whether to run") ||
      localName === "Check whether static-viz files changed" ||
      localName === "Check static-viz files changed"
    ) {
      return { caller: "backend-tests", localName, kind: "infra" };
    }
    return { caller: "backend-tests", localName, kind: "backend-non-shard" };
  }

  if (apiName.startsWith("app-db-tests / ")) {
    const localName = apiName.slice("app-db-tests / ".length);
    if (localName === "app-db-tests-result") {
      return { caller: "app-db-tests", localName, kind: "app-db-result" };
    }
    if (/^(?:MariaDB|MySQL|Postgres)\b/.test(localName)) {
      return { caller: "app-db-tests", localName, kind: "app-db-shard" };
    }
    return { caller: "app-db-tests", localName, kind: "infra" };
  }

  return { caller: "other", localName: apiName, kind: "other" };
}

/**
 * Matches ONLY app-DB migration legs (`app-db-tests / MariaDB|MySQL|Postgres ... EE App DB Tests (Part 1)`).
 * Never matches Java's `backend-tests / Java 25 EE App DB Tests (Part 1)`.
 */
export function isAppDbSnapshotDriftJob(
  apiName: string,
  appDbSnapshotDrift: boolean,
): boolean {
  if (!appDbSnapshotDrift) {
    return false;
  }
  return /^app-db-tests \/ (?:MariaDB|MySQL|Postgres)\b.*EE App DB Tests \(Part 1\)$/.test(
    apiName,
  );
}

type RunIdentity = {
  repository: string;
  run_id: string;
  attempt: number;
  base: string;
  tested: string;
};

function identityMismatches(
  actual: Partial<RunIdentity> | undefined,
  expected: RunIdentity,
  prefix: string,
): string[] {
  const errs: string[] = [];
  if (actual?.repository !== expected.repository) {
    errs.push(`${prefix}-repository-mismatch`);
  }
  if (String(actual?.run_id) !== String(expected.run_id)) {
    errs.push(`${prefix}-run-id-mismatch`);
  }
  if (actual?.attempt !== expected.attempt) {
    errs.push(`${prefix}-attempt-mismatch`);
  }
  if (actual?.base !== expected.base) {
    errs.push(`${prefix}-base-mismatch`);
  }
  if (actual?.tested !== expected.tested) {
    errs.push(`${prefix}-tested-mismatch`);
  }
  return errs;
}

export function verifyShadowPlan(opts: {
  expectedIdentity: RunIdentity;
  producerPlanStatus: string;
  producerPlanDigest: string;
  meta: ShadowPlanMeta | null;
  planEdnGzBytes: Uint8Array | null;
}): PlanVerificationResult {
  const {
    expectedIdentity,
    producerPlanStatus,
    producerPlanDigest,
    meta,
    planEdnGzBytes,
  } = opts;

  if (!meta) {
    return {
      status: producerPlanStatus === "timeout" ? "timeout" : "missing-plan",
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: "Missing shadow-plan-meta.json artifact",
      errors: ["missing-plan-meta"],
      timings_ms: null,
    };
  }

  const idErrors: string[] = [];
  if (meta.schema !== 1) {
    idErrors.push(`invalid-meta-schema:${meta.schema}`);
  }
  idErrors.push(...identityMismatches(meta.identity, expectedIdentity, "meta"));

  if (idErrors.length > 0) {
    return {
      status: "unknown-invalid-plan",
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: idErrors.join("; "),
      errors: idErrors,
      timings_ms: meta.timings_ms ?? null,
    };
  }

  const nonPlannedStatuses = new Map<string, PlanVerificationResult["status"]>([
    ["fallback", "fallback"],
    ["fast-rejected", "fast-rejected"],
    ["timeout", "timeout"],
    ["transfer-error", "transfer-error"],
    ["verify-error", "verify-error"],
    ["error", "error"],
  ]);
  if (meta.status !== "planned") {
    if (producerPlanStatus === "planned") {
      return {
        status: "unknown-invalid-plan",
        affected_namespaces: [],
        plan_sha256: null,
        fallback_reason: `Producer reported planned but metadata has ${meta.status}`,
        errors: ["producer-meta-status-mismatch"],
        timings_ms: meta.timings_ms ?? null,
      };
    }
    const status =
      nonPlannedStatuses.get(meta.status) ?? "unknown-invalid-plan";
    return {
      status,
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: meta.fallback_reason ?? meta.rejected_sample ?? null,
      errors:
        status === "unknown-invalid-plan"
          ? [`unknown-meta-status:${meta.status}`]
          : [],
      timings_ms: meta.timings_ms ?? null,
    };
  }

  // Status is "planned": verify independent producer job-output digest against BOTH meta and decompressed EDN
  const errors: string[] = [];
  if (!/^[0-9a-f]{64}$/.test(producerPlanDigest)) {
    errors.push("missing-or-invalid-producer-digest");
  }
  if (!meta.plan_sha256 || !/^[0-9a-f]{64}$/.test(meta.plan_sha256)) {
    errors.push("missing-or-invalid-meta-digest");
  }
  if (
    producerPlanDigest &&
    meta.plan_sha256 &&
    producerPlanDigest !== meta.plan_sha256
  ) {
    errors.push("producer-digest-differs-from-meta");
  }
  if (!planEdnGzBytes || planEdnGzBytes.length === 0) {
    errors.push("missing-plan-edn-gz");
    return {
      status: "unknown-invalid-plan",
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: errors.join(", "),
      errors,
      timings_ms: meta.timings_ms ?? null,
    };
  }

  let rawEdn: Buffer;
  try {
    rawEdn = gunzipSync(planEdnGzBytes);
  } catch {
    errors.push("corrupt-plan-edn-gz");
    return {
      status: "unknown-invalid-plan",
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: errors.join(", "),
      errors,
      timings_ms: meta.timings_ms ?? null,
    };
  }

  const computedDigest = createHash("sha256")
    .update(new Uint8Array(rawEdn))
    .digest("hex");
  if (producerPlanDigest && computedDigest !== producerPlanDigest) {
    errors.push("edn-digest-differs-from-producer-output");
  }
  if (meta.plan_sha256 && computedDigest !== meta.plan_sha256) {
    errors.push("edn-digest-differs-from-meta");
  }

  let ednAffected: string[] = [];
  try {
    const parsed = parseEdn(rawEdn.toString("utf8"));
    if (!(parsed instanceof Map)) {
      errors.push("edn-root-not-map");
    } else {
      const ednId = parsed.get(":identity");
      if (!(ednId instanceof Map)) {
        errors.push("edn-missing-identity");
      } else {
        if (ednId.get(":repository") !== expectedIdentity.repository) {
          errors.push("edn-repository-mismatch");
        }
        if (String(ednId.get(":run-id")) !== String(expectedIdentity.run_id)) {
          errors.push("edn-run-id-mismatch");
        }
        if (ednId.get(":attempt") !== expectedIdentity.attempt) {
          errors.push("edn-attempt-mismatch");
        }
        if (ednId.get(":base") !== expectedIdentity.base) {
          errors.push("edn-base-mismatch");
        }
        if (ednId.get(":tested") !== expectedIdentity.tested) {
          errors.push("edn-tested-mismatch");
        }
      }
      const affected = parsed.get(":affected");
      if (!(affected instanceof Map)) {
        errors.push("edn-missing-affected-map");
      } else {
        ednAffected = [...affected.keys()].sort();
        const metaAffected = [...(meta.affected_namespaces ?? [])].sort();
        if (
          ednAffected.length !== metaAffected.length ||
          ednAffected.some((ns, idx) => ns !== metaAffected[idx])
        ) {
          errors.push("edn-affected-differs-from-meta");
        }
      }
    }
  } catch (err) {
    errors.push(
      `edn-parse-error:${err instanceof Error ? err.message : String(err)}`,
    );
  }

  if (errors.length > 0) {
    return {
      status: "unknown-invalid-plan",
      affected_namespaces: [],
      plan_sha256: null,
      fallback_reason: errors.join(", "),
      errors,
      timings_ms: meta.timings_ms ?? null,
    };
  }

  return {
    status: "planned",
    affected_namespaces: ednAffected,
    plan_sha256: computedDigest,
    fallback_reason: null,
    errors: [],
    timings_ms: meta.timings_ms ?? null,
  };
}

function bundleIdentityMatches(
  bundle: ShardEvidenceBundle,
  expected: RunIdentity,
): string[] {
  const errs =
    bundle.schema === 1 ? [] : [`invalid-shard-schema:${bundle.schema}`];
  return [...errs, ...identityMismatches(bundle.identity, expected, "shard")];
}

function makeEmptyShard(
  job: WorkflowJobRecord,
  caller: "backend-tests" | "app-db-tests",
  overrides: Partial<ReconciledShard>,
): ReconciledShard {
  return {
    job_id: job.id,
    job_name: job.name,
    caller,
    job_conclusion: job.conclusion,
    shadow_scope: "in-scope",
    out_of_scope_reason: null,
    reconciliation_status: "unknown",
    unknown_reasons: [],
    discovered_count: null,
    executed_count: null,
    predicted_selected_count: null,
    unattributed_missing_executions_count: null,
    failing_var_count: 0,
    predicted_selected_failures: [],
    predicted_omissions: [],
    unattributed_varless_errors: [],
    quarantine: {
      status: "not-run",
      raw_test_outcome: null,
      configured_enforce: null,
      dry_run: null,
      enforced: null,
      inconclusive: null,
      suite_exempt_glob: null,
      per_id_exemptions: [],
      unquarantined_failures: [],
      unquarantined_predicted_omissions: [],
    },
    timings_ms: null,
    ...overrides,
  };
}

function buildQuarantineSummary(
  bundle: ShardEvidenceBundle,
  unquarantinedPredictedOmissions: string[] | null,
): ReconciledShard["quarantine"] {
  const verdict = bundle.quarantine.verdict;
  const perIdExemptions = verdict
    ? verdict.quarantined.map((t) =>
        t.test_path ? `${t.test_path}/${t.test_name}` : t.test_name,
      )
    : [];
  const unquarantinedFailures = verdict
    ? verdict.unquarantined.map((t) =>
        t.test_path ? `${t.test_path}/${t.test_name}` : t.test_name,
      )
    : [];
  return {
    status: bundle.quarantine.status,
    raw_test_outcome: bundle.raw_test_outcome,
    configured_enforce:
      verdict?.configured_enforce ?? bundle.configured_enforce_quarantine,
    dry_run: verdict?.dry_run ?? !bundle.configured_enforce_quarantine,
    enforced: verdict?.enforced ?? null,
    inconclusive: verdict?.inconclusive ?? null,
    suite_exempt_glob: verdict?.suite_exempt_glob ?? null,
    per_id_exemptions: perIdExemptions,
    unquarantined_failures: unquarantinedFailures,
    unquarantined_predicted_omissions: unquarantinedPredictedOmissions,
  };
}

export type ExpectedShardContract = {
  caller: "backend-tests" | "app-db-tests";
  localName: string;
  suite: "backend" | "app-db";
  version: string;
  shard: string;
  artifactShardKey: string;
  configuration: {
    only: string | string[];
    partitionTotal: number | null;
    partitionIndex: number | null;
    onlyTags: string[] | null;
    excludeTags: string[];
  };
};

const APP_DB_VERSION_JUNIT_NAME: Record<string, string> = {
  "MariaDB 10.6": "be-tests-mariadb-10-6-ee",
  "MariaDB Latest": "be-tests-mariadb-latest-ee",
  "MySQL 8": "be-tests-mysql-8-ee",
  "MySQL 9": "be-tests-mysql-9-ee",
  "Postgres 14.x": "be-tests-postgres-ee",
  "Postgres Latest": "be-tests-postgres-latest-ee",
};

const APP_DB_COMMON_EXCLUDES = [
  "mb/driver-tests",
  "mb/transforms-python-test",
  "mb/old-migrations-test",
];

const BACKEND_COMMON_EXCLUDES = ["mb/driver-tests", "mb/old-migrations-test"];

export function expectedShardContract(
  apiName: string,
): ExpectedShardContract | null {
  if (apiName.startsWith("backend-tests / ")) {
    const localName = apiName.slice("backend-tests / ".length);
    const javaMatch = localName.match(/^Java ([0-9]+) (.+)$/);
    if (!javaMatch) {
      return null;
    }
    const version = `java-${javaMatch[1]}`;
    const jobTitle = javaMatch[2];
    if (jobTitle === "Enterprise Tests") {
      return {
        caller: "backend-tests",
        localName,
        suite: "backend",
        version,
        shard: "ee",
        artifactShardKey: "ee",
        configuration: {
          only: "enterprise/backend/test",
          partitionTotal: null,
          partitionIndex: null,
          onlyTags: null,
          excludeTags: BACKEND_COMMON_EXCLUDES,
        },
      };
    }
    const partMatch = jobTitle.match(/^(EE|OSS) App DB Tests \(Part ([12])\)$/);
    if (partMatch) {
      const ed = partMatch[1].toLowerCase();
      const part = Number.parseInt(partMatch[2], 10);
      const shardKey = `${ed}-app-db-${part}`;
      return {
        caller: "backend-tests",
        localName,
        suite: "backend",
        version,
        shard: shardKey,
        artifactShardKey: shardKey,
        configuration: {
          only: ["test", ".clj-kondo/test"],
          partitionTotal: 2,
          partitionIndex: part - 1,
          onlyTags: null,
          excludeTags: BACKEND_COMMON_EXCLUDES,
        },
      };
    }
    return null;
  }

  if (apiName.startsWith("app-db-tests / ")) {
    const localName = apiName.slice("app-db-tests / ".length);
    const versionEntry = Object.entries(APP_DB_VERSION_JUNIT_NAME).find(
      ([prefix]) => localName.startsWith(`${prefix} `),
    );
    if (!versionEntry) {
      return null;
    }
    const [prefix, junitName] = versionEntry;
    const shard = localName.slice(prefix.length + 1);
    if (shard === "Enterprise Tests") {
      return {
        caller: "app-db-tests",
        localName,
        suite: "app-db",
        version: junitName,
        shard,
        artifactShardKey: "enterprise-tests",
        configuration: {
          only: "enterprise/backend/test",
          partitionTotal: null,
          partitionIndex: null,
          onlyTags: null,
          excludeTags: APP_DB_COMMON_EXCLUDES,
        },
      };
    }
    if (shard === "EE App DB Tests (Part 1)") {
      return {
        caller: "app-db-tests",
        localName,
        suite: "app-db",
        version: junitName,
        shard,
        artifactShardKey: "ee-app-db-tests-part-1",
        configuration: {
          only: "test",
          partitionTotal: null,
          partitionIndex: null,
          onlyTags: ["mb/app-db-migrations-test"],
          excludeTags: APP_DB_COMMON_EXCLUDES,
        },
      };
    }
    const partMatch = shard.match(/^EE App DB Tests \(Part ([234])\)$/);
    if (partMatch) {
      const part = Number.parseInt(partMatch[1], 10);
      return {
        caller: "app-db-tests",
        localName,
        suite: "app-db",
        version: junitName,
        shard,
        artifactShardKey: `ee-app-db-tests-part-${part}`,
        configuration: {
          only: "test",
          partitionTotal: 3,
          partitionIndex: part - 2,
          onlyTags: null,
          excludeTags: [...APP_DB_COMMON_EXCLUDES, "mb/app-db-migrations-test"],
        },
      };
    }
  }
  return null;
}

function normalizeTagList(value: unknown): string[] | null {
  if (value === undefined || value === null) {
    return null;
  }
  if (!Array.isArray(value)) {
    return null;
  }
  return value.map((v) => String(v).replace(/^:/, "")).sort();
}

function sameStringSet(a: string[] | null, b: string[] | null): boolean {
  if (a === null && b === null) {
    return true;
  }
  if (a === null || b === null || a.length !== b.length) {
    return false;
  }
  return a.every((v, idx) => v === b[idx]);
}

function sameOnly(actual: unknown, expected: string | string[]): boolean {
  if (typeof expected === "string") {
    return actual === expected;
  }
  return (
    Array.isArray(actual) &&
    actual.length === expected.length &&
    actual.every((v, idx) => v === expected[idx])
  );
}

export function validateShardContract(opts: {
  identity: RunIdentity;
  job: WorkflowJobRecord;
  artifactName: string;
  bundle: ShardEvidenceBundle;
}): string[] {
  const { identity, job, artifactName, bundle } = opts;
  const contract = expectedShardContract(job.name);
  if (!contract) {
    return [`unknown-shard-contract:${job.name}`];
  }
  const errs: string[] = [];
  if (
    bundle.identity.job_id &&
    String(bundle.identity.job_id) !== String(job.id)
  ) {
    errs.push(`shard-job-id-mismatch:${bundle.identity.job_id}!=${job.id}`);
  }
  const canonicalBundleJobName = bundle.identity.job_name.startsWith(
    `${contract.caller} / `,
  )
    ? bundle.identity.job_name
    : `${contract.caller} / ${bundle.identity.job_name}`;
  if (canonicalBundleJobName !== job.name) {
    errs.push(`shard-job-name-mismatch:${canonicalBundleJobName}!=${job.name}`);
  }
  const expectedArtifact = `backend-shadow-shard-${identity.run_id}-attempt-${identity.attempt}-${contract.suite}-${contract.version}-${contract.artifactShardKey}`;
  if (artifactName !== expectedArtifact) {
    errs.push(
      `shard-artifact-name-mismatch:${artifactName}!=${expectedArtifact}`,
    );
  }
  if (bundle.identity.suite !== contract.suite) {
    errs.push(
      `shard-suite-mismatch:${bundle.identity.suite}!=${contract.suite}`,
    );
  }
  if (bundle.identity.version !== contract.version) {
    errs.push(
      `shard-version-mismatch:${bundle.identity.version}!=${contract.version}`,
    );
  }
  if (bundle.identity.shard !== contract.shard) {
    errs.push(
      `shard-name-mismatch:${bundle.identity.shard}!=${contract.shard}`,
    );
  }
  const cfg = bundle.configuration;
  if (!cfg || typeof cfg !== "object") {
    errs.push("shard-missing-configuration");
    return errs;
  }
  if (!sameOnly(cfg.only, contract.configuration.only)) {
    errs.push("shard-config-only-mismatch");
  }
  const actualTotal =
    cfg["partition/total"] === undefined ? null : cfg["partition/total"];
  const actualIndex =
    cfg["partition/index"] === undefined ? null : cfg["partition/index"];
  if (actualTotal !== contract.configuration.partitionTotal) {
    errs.push(
      `shard-config-partition-total-mismatch:${String(actualTotal)}!=${String(contract.configuration.partitionTotal)}`,
    );
  }
  if (actualIndex !== contract.configuration.partitionIndex) {
    errs.push(
      `shard-config-partition-index-mismatch:${String(actualIndex)}!=${String(contract.configuration.partitionIndex)}`,
    );
  }
  const actualOnlyTags = normalizeTagList(cfg["only-tags"]);
  const expectedOnlyTags = contract.configuration.onlyTags
    ? [...contract.configuration.onlyTags].sort()
    : null;
  if (!sameStringSet(actualOnlyTags, expectedOnlyTags)) {
    errs.push("shard-config-only-tags-mismatch");
  }
  const actualExcludeTags = normalizeTagList(cfg["exclude-tags"]) ?? [];
  const expectedExcludeTags = [...contract.configuration.excludeTags].sort();
  if (!sameStringSet(actualExcludeTags, expectedExcludeTags)) {
    errs.push("shard-config-exclude-tags-mismatch");
  }
  return errs;
}

function reconcileSingleShard(opts: {
  identity: RunIdentity;
  job: WorkflowJobRecord;
  caller: "backend-tests" | "app-db-tests";
  appDbSnapshotDrift: boolean;
  plan: PlanVerificationResult;
  affectedSet: Set<string>;
  matched: { artifactName: string; bundle: ShardEvidenceBundle } | undefined;
}): ReconciledShard {
  const {
    identity,
    job,
    caller,
    appDbSnapshotDrift,
    plan,
    affectedSet,
    matched,
  } = opts;
  if (job.conclusion === "skipped") {
    return makeEmptyShard(job, caller, {
      shadow_scope: "skipped",
      reconciliation_status: "skipped",
    });
  }
  if (isAppDbSnapshotDriftJob(job.name, appDbSnapshotDrift)) {
    return makeEmptyShard(job, caller, {
      shadow_scope: "out-of-scope",
      out_of_scope_reason: "app-db-snapshot-drift",
      reconciliation_status: "out-of-scope",
    });
  }
  if (!matched) {
    const reason =
      job.conclusion === "cancelled"
        ? "job-cancelled"
        : job.conclusion === "timed_out"
          ? "job-timed-out"
          : "missing-shard-artifact";
    return makeEmptyShard(job, caller, {
      unknown_reasons: [reason],
      quarantine: {
        status: "unknown",
        raw_test_outcome: null,
        configured_enforce: null,
        dry_run: null,
        enforced: null,
        inconclusive: null,
        suite_exempt_glob: null,
        per_id_exemptions: [],
        unquarantined_failures: [],
        unquarantined_predicted_omissions: null,
      },
    });
  }

  const bundle = matched.bundle;
  const contractErrors = validateShardContract({
    identity,
    job,
    artifactName: matched.artifactName,
    bundle,
  });
  if (!bundle.integrity_ok || contractErrors.length > 0) {
    return makeEmptyShard(job, caller, {
      unknown_reasons: [...bundle.unknown_reasons, ...contractErrors],
      discovered_count: bundle.discovery.ok
        ? bundle.discovery.discovered_count
        : null,
      executed_count: bundle.junit.ok ? bundle.junit.executed_var_count : null,
      unattributed_missing_executions_count: bundle.discovery.ok
        ? bundle.junit.unattributed_missing_executions_count
        : null,
      failing_var_count: bundle.junit.failing_var_testcases.length,
      unattributed_varless_errors: bundle.junit.varless_errors,
      quarantine: buildQuarantineSummary(bundle, null),
      timings_ms: bundle.timings_ms,
    });
  }

  if (plan.status !== "planned") {
    const isUnknownPlan =
      plan.status === "unknown-invalid-plan" || plan.status === "missing-plan";
    return makeEmptyShard(job, caller, {
      reconciliation_status: isUnknownPlan ? "unknown" : "plan-not-narrowed",
      unknown_reasons: isUnknownPlan
        ? [`plan:${plan.status}`, ...plan.errors]
        : [],
      discovered_count: bundle.discovery.discovered_count,
      executed_count: bundle.junit.executed_var_count,
      unattributed_missing_executions_count:
        bundle.junit.unattributed_missing_executions_count,
      failing_var_count: bundle.junit.failing_var_testcases.length,
      unattributed_varless_errors: bundle.junit.varless_errors,
      quarantine: buildQuarantineSummary(bundle, isUnknownPlan ? null : []),
      timings_ms: bundle.timings_ms,
    });
  }

  const predictedSelectedIds = bundle.discovery.ordered_ids.filter((id) => {
    const slash = id.indexOf("/");
    return slash > 0 && affectedSet.has(id.slice(0, slash));
  });
  const predictedSelectedFailures = bundle.junit.failing_var_testcases.filter(
    (tc) => affectedSet.has(tc.classname),
  );
  const predictedOmissions = bundle.junit.failing_var_testcases.filter(
    (tc) => !affectedSet.has(tc.classname),
  );
  const verdict = bundle.quarantine.verdict;
  let unquarantinedPredictedOmissions: string[] | null = [];
  if (predictedOmissions.length > 0) {
    if (
      bundle.quarantine.status === "unknown" ||
      !verdict ||
      verdict.inconclusive
    ) {
      unquarantinedPredictedOmissions = null;
    } else if (verdict.suite_exempt_glob) {
      unquarantinedPredictedOmissions = [];
    } else {
      const exemptSet = new Set(
        verdict.quarantined.map((t) =>
          t.test_path ? `${t.test_path}/${t.test_name}` : t.test_name,
        ),
      );
      unquarantinedPredictedOmissions = predictedOmissions
        .map((tc) => tc.id)
        .filter((id) => !exemptSet.has(id));
    }
  }

  const hasOmittedNamespaces =
    predictedSelectedIds.length < bundle.discovery.discovered_count;
  const status: ReconciledShard["reconciliation_status"] =
    predictedOmissions.length > 0
      ? "predicted-omission"
      : bundle.junit.varless_errors.length > 0 && hasOmittedNamespaces
        ? "unknown-unattributed-error"
        : "reconciled";

  return makeEmptyShard(job, caller, {
    reconciliation_status: status,
    unknown_reasons:
      status === "unknown-unattributed-error"
        ? ["unattributed-varless-error-with-omissions"]
        : [],
    discovered_count: bundle.discovery.discovered_count,
    executed_count: bundle.junit.executed_var_count,
    predicted_selected_count: predictedSelectedIds.length,
    unattributed_missing_executions_count:
      bundle.junit.unattributed_missing_executions_count,
    failing_var_count: bundle.junit.failing_var_testcases.length,
    predicted_selected_failures: predictedSelectedFailures,
    predicted_omissions: predictedOmissions,
    unattributed_varless_errors: bundle.junit.varless_errors,
    quarantine: buildQuarantineSummary(bundle, unquarantinedPredictedOmissions),
    timings_ms: bundle.timings_ms,
  });
}

export function reconcileRun(opts: {
  identity: RunReconciliationReport["identity"];
  plan: PlanVerificationResult;
  jobs: WorkflowJobRecord[];
  shardBundles: { artifactName: string; bundle: ShardEvidenceBundle }[];
  backendTestsResult: string | null;
  appDbTestsResult: string | null;
  appDbSnapshotDrift: boolean;
}): RunReconciliationReport {
  const {
    identity,
    plan,
    jobs,
    shardBundles,
    backendTestsResult,
    appDbTestsResult,
    appDbSnapshotDrift,
  } = opts;

  let beResultJobConclusion: string | null = null;
  let appDbResultJobConclusion: string | null = null;
  const nonShardBackendJobs: { name: string; conclusion: string | null }[] = [];
  const expectedShardJobs: {
    job: WorkflowJobRecord;
    caller: "backend-tests" | "app-db-tests";
  }[] = [];

  for (const job of jobs) {
    const parsed = parseSuiteJobName(job.name);
    if (parsed.kind === "backend-result") {
      beResultJobConclusion = job.conclusion;
    } else if (parsed.kind === "app-db-result") {
      appDbResultJobConclusion = job.conclusion;
    } else if (parsed.kind === "backend-non-shard") {
      nonShardBackendJobs.push({ name: job.name, conclusion: job.conclusion });
    } else if (parsed.kind === "backend-shard") {
      expectedShardJobs.push({ job, caller: "backend-tests" });
    } else if (parsed.kind === "app-db-shard") {
      expectedShardJobs.push({ job, caller: "app-db-tests" });
    }
  }

  const byJobId = new Map<
    string,
    { artifactName: string; bundle: ShardEvidenceBundle }
  >();
  const byJobName = new Map<
    string,
    { artifactName: string; bundle: ShardEvidenceBundle }
  >();
  const orphanArtifacts: string[] = [];
  const consumedArtifacts = new Set<string>();

  for (const entry of shardBundles) {
    const idErrs = bundleIdentityMatches(entry.bundle, identity);
    if (idErrs.length > 0) {
      orphanArtifacts.push(`${entry.artifactName}:${idErrs.join(",")}`);
      continue;
    }
    const callerPrefix =
      entry.bundle.identity.suite === "app-db"
        ? "app-db-tests / "
        : "backend-tests / ";
    const fullName = entry.bundle.identity.job_name.startsWith(callerPrefix)
      ? entry.bundle.identity.job_name
      : `${callerPrefix}${entry.bundle.identity.job_name}`;
    if (entry.bundle.identity.job_id) {
      byJobId.set(String(entry.bundle.identity.job_id), entry);
    }
    byJobName.set(fullName, entry);
  }

  const affectedSet = new Set(plan.affected_namespaces);
  const reconciledShards: ReconciledShard[] = [];
  for (const { job, caller } of expectedShardJobs) {
    const matched = byJobId.get(String(job.id)) ?? byJobName.get(job.name);
    if (
      matched &&
      job.conclusion !== "skipped" &&
      !isAppDbSnapshotDriftJob(job.name, appDbSnapshotDrift)
    ) {
      consumedArtifacts.add(matched.artifactName);
    }
    reconciledShards.push(
      reconcileSingleShard({
        identity,
        job,
        caller,
        appDbSnapshotDrift,
        plan,
        affectedSet,
        matched,
      }),
    );
  }

  for (const entry of shardBundles) {
    if (
      !consumedArtifacts.has(entry.artifactName) &&
      !orphanArtifacts.some((o) => o.startsWith(`${entry.artifactName}:`))
    ) {
      orphanArtifacts.push(`${entry.artifactName}:unmatched-job`);
    }
  }

  let totalUnquarantinedOmissions: number | null = 0;
  for (const shard of reconciledShards) {
    if (shard.quarantine.unquarantined_predicted_omissions === null) {
      totalUnquarantinedOmissions = null;
      break;
    }
    totalUnquarantinedOmissions +=
      shard.quarantine.unquarantined_predicted_omissions.length;
  }

  return {
    schema: 1,
    identity,
    plan,
    suite_results: {
      backend_tests_result: backendTestsResult,
      app_db_tests_result: appDbTestsResult,
      be_tests_result_job_conclusion: beResultJobConclusion,
      app_db_tests_result_job_conclusion: appDbResultJobConclusion,
      non_shard_backend_jobs: nonShardBackendJobs,
      app_db_snapshot_drift: appDbSnapshotDrift,
    },
    summary: {
      expected_in_scope_shards: reconciledShards.filter(
        (s) => s.shadow_scope === "in-scope",
      ).length,
      reconciled_shards: reconciledShards.filter(
        (s) => s.reconciliation_status === "reconciled",
      ).length,
      predicted_omission_shards: reconciledShards.filter(
        (s) => s.reconciliation_status === "predicted-omission",
      ).length,
      unknown_shards: reconciledShards.filter(
        (s) =>
          s.reconciliation_status === "unknown" ||
          s.reconciliation_status === "unknown-unattributed-error",
      ).length,
      out_of_scope_shards: reconciledShards.filter(
        (s) => s.shadow_scope === "out-of-scope",
      ).length,
      skipped_shards: reconciledShards.filter(
        (s) => s.shadow_scope === "skipped",
      ).length,
      total_predicted_omissions: reconciledShards.reduce(
        (sum, s) => sum + s.predicted_omissions.length,
        0,
      ),
      total_unquarantined_predicted_omissions: totalUnquarantinedOmissions,
      total_unattributed_varless_errors: reconciledShards.reduce(
        (sum, s) => sum + s.unattributed_varless_errors.length,
        0,
      ),
      orphan_artifacts: orphanArtifacts,
    },
    shards: reconciledShards,
  };
}

// ---------- Independent Attempt Inventory Helpers (--mode inventory) ----------

export type TimeWindow = { startIso: string; endIso: string };

export function splitDateWindows(
  sinceIso: string,
  untilIso: string,
  maxWindowHours = 6,
): TimeWindow[] {
  const startMs = Date.parse(sinceIso);
  const endMs = Date.parse(untilIso);
  if (
    !Number.isFinite(startMs) ||
    !Number.isFinite(endMs) ||
    endMs <= startMs
  ) {
    throw new Error(
      `Invalid inventory time window: ${sinceIso} .. ${untilIso}`,
    );
  }
  const stepMs = Math.max(1, maxWindowHours) * 3600 * 1000;
  const windows: TimeWindow[] = [];
  for (let cur = startMs; cur < endMs; cur += stepMs) {
    const next = Math.min(endMs, cur + stepMs);
    windows.push({
      startIso: new Date(cur).toISOString(),
      endIso: new Date(next).toISOString(),
    });
  }
  return windows;
}

export type DenominatorState =
  | "planned"
  | "fallback"
  | "fast-rejected"
  | "gate-excluded"
  | "cancelled"
  | "timeout"
  | "transfer-error"
  | "missing-artifact"
  | "unknown";

export function classifyAttemptDenominator(opts: {
  attempt1Conclusion: string | null;
  shadowPlanJobConclusion: string | null;
  planMetaStatus: string | null;
  hasPlanArtifact: boolean;
  hasValidReconcileArtifact: boolean;
  reconcileUnknownShards: number;
}): DenominatorState {
  if (opts.attempt1Conclusion === "cancelled") {
    return "cancelled";
  }
  if (opts.attempt1Conclusion === "timed_out") {
    return "timeout";
  }
  if (
    opts.shadowPlanJobConclusion === null ||
    opts.shadowPlanJobConclusion === "skipped"
  ) {
    return "gate-excluded";
  }
  if (!opts.hasPlanArtifact) {
    if (opts.shadowPlanJobConclusion === "cancelled") {
      return "cancelled";
    }
    if (opts.shadowPlanJobConclusion === "timed_out") {
      return "timeout";
    }
    return "missing-artifact";
  }
  switch (opts.planMetaStatus) {
    case "planned":
      if (!opts.hasValidReconcileArtifact || opts.reconcileUnknownShards > 0) {
        return "unknown";
      }
      return "planned";
    case "fallback":
      return "fallback";
    case "fast-rejected":
      return "fast-rejected";
    case "timeout":
      return "timeout";
    case "transfer-error":
      return "transfer-error";
    default:
      return "unknown";
  }
}

export type ReconcileSummaryFile = {
  schema: number;
  identity: {
    repository: string;
    run_id: string;
    attempt: number;
  };
  plan_status: string;
  summary: {
    unknown_shards: number;
    total_predicted_omissions: number;
    total_unquarantined_predicted_omissions: number | null;
  };
};

export type InventoryAttemptRecord = {
  run_id: number;
  attempt: 1;
  head_sha: string;
  attempt1_status: string | null;
  attempt1_conclusion: string | null;
  latest_conclusion: string | null;
  pr_number: number | null;
  pr_state: string | null;
  pr_merged: boolean | null;
  created_at: string | null;
  updated_at: string | null;
  shadow_plan_job_conclusion: string | null;
  be_tests_result: string | null;
  app_db_tests_result: string | null;
  has_plan_artifact: boolean;
  has_reconcile_artifact: boolean;
  plan_meta_status: string | null;
  plan_fallback_reason: string | null;
  reconcile_unknown_shards: number | null;
  reconcile_predicted_omissions: number | null;
  denominator_state: DenominatorState;
  telemetry: {
    total_runner_minutes: number;
    shadow_runner_minutes: number;
    max_queue_delay_seconds: number | null;
  };
};

export function buildInventoryAttemptRecord(opts: {
  repository: string;
  runId: number;
  headSha: string;
  attempt1Status: string | null;
  attempt1Conclusion: string | null;
  latestConclusion: string | null;
  prNumber: number | null;
  prState: string | null;
  prMerged: boolean | null;
  createdAt: string | null;
  updatedAt: string | null;
  jobs: WorkflowJobRecord[];
  hasPlanArtifact: boolean;
  hasReconcileArtifact: boolean;
  planMeta: ShadowPlanMeta | null;
  reconcileSummary: ReconcileSummaryFile | null;
}): InventoryAttemptRecord {
  const {
    repository,
    runId,
    headSha,
    attempt1Status,
    attempt1Conclusion,
    latestConclusion,
    prNumber,
    prState,
    prMerged,
    createdAt,
    updatedAt,
    jobs,
    hasPlanArtifact,
    hasReconcileArtifact,
    planMeta,
    reconcileSummary,
  } = opts;

  const validPlanMeta =
    planMeta &&
    planMeta.schema === 1 &&
    planMeta.identity?.repository === repository &&
    String(planMeta.identity?.run_id) === String(runId) &&
    planMeta.identity?.attempt === 1
      ? planMeta
      : null;
  const validReconcileSummary =
    reconcileSummary &&
    reconcileSummary.schema === 1 &&
    reconcileSummary.identity?.repository === repository &&
    String(reconcileSummary.identity?.run_id) === String(runId) &&
    reconcileSummary.identity?.attempt === 1
      ? reconcileSummary
      : null;

  const shadowPlanJob = jobs.find((j) =>
    j.name.includes("backend-shadow-plan"),
  );
  const beResultJob = jobs.find(
    (j) => j.name === "backend-tests / be-tests-result",
  );
  const appDbResultJob = jobs.find(
    (j) => j.name === "app-db-tests / app-db-tests-result",
  );
  const telemetry = computeRunnerTelemetry(jobs);

  return {
    run_id: runId,
    attempt: 1,
    head_sha: headSha,
    attempt1_status: attempt1Status,
    attempt1_conclusion: attempt1Conclusion,
    latest_conclusion: latestConclusion,
    pr_number: prNumber,
    pr_state: prState,
    pr_merged: prMerged,
    created_at: createdAt,
    updated_at: updatedAt,
    shadow_plan_job_conclusion: shadowPlanJob?.conclusion ?? null,
    be_tests_result: beResultJob?.conclusion ?? null,
    app_db_tests_result: appDbResultJob?.conclusion ?? null,
    has_plan_artifact: hasPlanArtifact,
    has_reconcile_artifact: hasReconcileArtifact,
    plan_meta_status: validPlanMeta?.status ?? null,
    plan_fallback_reason: validPlanMeta?.fallback_reason ?? null,
    reconcile_unknown_shards: validReconcileSummary
      ? validReconcileSummary.summary.unknown_shards
      : null,
    reconcile_predicted_omissions: validReconcileSummary
      ? validReconcileSummary.summary.total_predicted_omissions
      : null,
    denominator_state: classifyAttemptDenominator({
      attempt1Conclusion,
      shadowPlanJobConclusion: shadowPlanJob?.conclusion ?? null,
      planMetaStatus: validPlanMeta?.status ?? null,
      hasPlanArtifact,
      hasValidReconcileArtifact: validReconcileSummary !== null,
      reconcileUnknownShards:
        validReconcileSummary?.summary.unknown_shards ?? 0,
    }),
    telemetry,
  };
}

export function computeRunnerTelemetry(jobs: WorkflowJobRecord[]): {
  total_runner_minutes: number;
  shadow_runner_minutes: number;
  max_queue_delay_seconds: number | null;
} {
  let totalSec = 0;
  let shadowSec = 0;
  let maxQueue: number | null = null;
  for (const job of jobs) {
    if (job.started_at && job.completed_at) {
      const dur = Math.max(
        0,
        (Date.parse(job.completed_at) - Date.parse(job.started_at)) / 1000,
      );
      totalSec += dur;
      if (job.name.includes("backend-shadow")) {
        shadowSec += dur;
      }
    }
    if (job.created_at && job.started_at) {
      const q = Math.max(
        0,
        (Date.parse(job.started_at) - Date.parse(job.created_at)) / 1000,
      );
      maxQueue = maxQueue === null ? q : Math.max(maxQueue, q);
    }
  }
  return {
    total_runner_minutes: Math.round((totalSec / 60) * 100) / 100,
    shadow_runner_minutes: Math.round((shadowSec / 60) * 100) / 100,
    max_queue_delay_seconds: maxQueue === null ? null : Math.round(maxQueue),
  };
}

export function computeRateLimitDelayMs(
  headers: { get(name: string): string | null },
  nowMs = Date.now(),
): number | null {
  const retryAfter = headers.get("retry-after");
  if (retryAfter && /^[0-9]+$/.test(retryAfter.trim())) {
    return (Number.parseInt(retryAfter.trim(), 10) + 1) * 1000;
  }
  const remaining = headers.get("x-ratelimit-remaining");
  const reset = headers.get("x-ratelimit-reset");
  if (remaining === "0" && reset && /^[0-9]+$/.test(reset.trim())) {
    const resetMs = Number.parseInt(reset.trim(), 10) * 1000;
    return Math.max(1000, resetMs - nowMs + 1000);
  }
  return null;
}

function readOwnProp(obj: unknown, key: string): unknown {
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
    return undefined;
  }
  const entry = Object.entries(obj).find(([k]) => k === key);
  return entry ? entry[1] : undefined;
}

function readStringProp(obj: unknown, key: string): string | null {
  const val = readOwnProp(obj, key);
  return typeof val === "string" ? val : null;
}

function readNumberProp(obj: unknown, key: string): number | null {
  const val = readOwnProp(obj, key);
  return typeof val === "number" && Number.isFinite(val) ? val : null;
}

function readBoolProp(obj: unknown, key: string): boolean | null {
  const val = readOwnProp(obj, key);
  return typeof val === "boolean" ? val : null;
}

export type CommitPullRecord = {
  number: number;
  state: string;
  merged_at: string | null;
  head?: { sha?: string; ref?: string };
};

export function extractRunPrNumber(pullRequests: unknown): number | null {
  if (!Array.isArray(pullRequests) || pullRequests.length === 0) {
    return null;
  }
  const num = readNumberProp(pullRequests[0], "number");
  return num !== null && Number.isInteger(num) && num > 0 ? num : null;
}

/**
 * Select a unique PR whose head matches `headSha` or whose commit list contains `headSha`.
 * Rejects ambiguous (>1) or unmatched (0) candidates instead of guessing `pulls[0]`.
 */
export function selectUniquePrForHeadSha(
  pulls: CommitPullRecord[],
  headSha: string,
  commitMemberPrNumbers?: ReadonlySet<number>,
): { number: number; state: string; merged: boolean } | null {
  const matched = pulls.filter(
    (p) =>
      p.head?.sha === headSha ||
      Boolean(commitMemberPrNumbers && commitMemberPrNumbers.has(p.number)),
  );
  const uniqueByNumber = new Map<number, CommitPullRecord>();
  for (const pr of matched) {
    uniqueByNumber.set(pr.number, pr);
  }
  if (uniqueByNumber.size !== 1) {
    return null;
  }
  const [exact] = [...uniqueByNumber.values()];
  return {
    number: exact.number,
    state: exact.state,
    merged: exact.merged_at !== null,
  };
}

export function canReuseImmutableAttempt1(
  record: InventoryAttemptRecord,
): boolean {
  return (
    record.attempt1_status === "completed" &&
    record.denominator_state !== "unknown" &&
    record.denominator_state !== "missing-artifact"
  );
}

export function refreshMutableInventoryFields(
  cached: InventoryAttemptRecord,
  updates: {
    latestConclusion: string | null;
    updatedAt: string | null;
    prNumber?: number | null;
    prState?: string | null;
    prMerged?: boolean | null;
  },
): InventoryAttemptRecord {
  return {
    ...cached,
    latest_conclusion: updates.latestConclusion,
    updated_at: updates.updatedAt ?? cached.updated_at,
    pr_number:
      updates.prNumber !== undefined ? updates.prNumber : cached.pr_number,
    pr_state: updates.prState !== undefined ? updates.prState : cached.pr_state,
    pr_merged:
      updates.prMerged !== undefined ? updates.prMerged : cached.pr_merged,
  };
}

export function loadCheckpointRecords(
  checkpointPath: string,
): Map<number, InventoryAttemptRecord> {
  const map = new Map<number, InventoryAttemptRecord>();
  if (!checkpointPath || !existsSync(checkpointPath)) {
    return map;
  }
  const lines = readFileSync(checkpointPath, "utf8").split("\n");
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed) {
      continue;
    }
    try {
      const parsed: unknown = JSON.parse(trimmed);
      const runId = readNumberProp(parsed, "run_id");
      const attempt = readNumberProp(parsed, "attempt");
      const denom = readStringProp(parsed, "denominator_state");
      if (runId !== null && attempt === 1 && denom !== null) {
        // Checkpoint lines are written exclusively by appendCheckpointRecord and checked for run_id/attempt/state.
        const rec = parsed as InventoryAttemptRecord;
        map.set(rec.run_id, rec);
      }
    } catch {
      // Skip truncated final line from an interrupted write.
    }
  }
  return map;
}

export function appendCheckpointRecord(
  checkpointPath: string,
  record: InventoryAttemptRecord,
): void {
  if (!checkpointPath) {
    return;
  }
  appendFileSync(checkpointPath, `${JSON.stringify(record)}\n`, "utf8");
}

// GitHub API client with consistent rate-limit reset handling across JSON requests and artifact downloads.
const DEFAULT_MAX_RATE_LIMIT_WAIT_MS = 65 * 60 * 1000;

async function fetchWithRateLimit(
  url: string,
  token: string,
  opts?: { timeoutMs?: number; redirect?: "follow" | "error" | "manual" },
): Promise<Response> {
  const maxWaitMs = Number.parseInt(
    process.env.BACKEND_SHADOW_MAX_WAIT_MS ||
      String(DEFAULT_MAX_RATE_LIMIT_WAIT_MS),
    10,
  );
  let lastError: unknown;
  for (let attempt = 1; attempt <= 4; attempt += 1) {
    try {
      const res = await fetch(url, {
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: "application/vnd.github+json",
          "X-GitHub-Api-Version": "2022-11-28",
        },
        redirect: opts?.redirect ?? "follow",
        signal: AbortSignal.timeout(opts?.timeoutMs ?? 15_000),
      });
      if (res.ok) {
        return res;
      }
      if (res.status === 403 || res.status === 429) {
        const delay = computeRateLimitDelayMs(res.headers);
        if (delay !== null && delay <= maxWaitMs && attempt < 4) {
          await new Promise((r) => setTimeout(r, delay));
          continue;
        }
        throw new Error(`GitHub API rate limit (${res.status}) on ${url}`);
      }
      if (res.status >= 400 && res.status < 500) {
        throw new Error(`GitHub API ${res.status} on ${url}`);
      }
      lastError = new Error(`GitHub API ${res.status} on ${url}`);
    } catch (err) {
      if (err instanceof Error && err.message.startsWith("GitHub API 4")) {
        throw err;
      }
      lastError = err;
    }
    if (attempt < 4) {
      await new Promise((r) => setTimeout(r, 500 * attempt));
    }
  }
  throw lastError instanceof Error ? lastError : new Error(String(lastError));
}

async function ghApiJson(url: string, token: string): Promise<unknown> {
  const res = await fetchWithRateLimit(url, token);
  return res.json();
}

function parseWorkflowJob(item: unknown): WorkflowJobRecord | null {
  const id = readNumberProp(item, "id");
  const name = readStringProp(item, "name");
  const status = readStringProp(item, "status");
  if (id === null || name === null || status === null) {
    return null;
  }
  return {
    id,
    name,
    status,
    conclusion: readStringProp(item, "conclusion"),
    started_at: readStringProp(item, "started_at"),
    completed_at: readStringProp(item, "completed_at"),
    created_at: readStringProp(item, "created_at"),
  };
}

function parseCommitPullRecord(item: unknown): CommitPullRecord | null {
  const num = readNumberProp(item, "number");
  const state = readStringProp(item, "state");
  if (num === null || state === null) {
    return null;
  }
  const head = readOwnProp(item, "head");
  return {
    number: num,
    state,
    merged_at: readStringProp(item, "merged_at"),
    head: {
      sha: readStringProp(head, "sha") ?? undefined,
      ref: readStringProp(head, "ref") ?? undefined,
    },
  };
}

async function fetchAttemptJobs(
  repository: string,
  runId: string,
  attempt: number,
  token: string,
): Promise<WorkflowJobRecord[]> {
  const jobs: WorkflowJobRecord[] = [];
  for (let page = 1; page <= 20; page += 1) {
    const url = `https://api.github.com/repos/${repository}/actions/runs/${runId}/attempts/${attempt}/jobs?per_page=100&page=${page}`;
    const data = await ghApiJson(url, token);
    const totalCount = readNumberProp(data, "total_count") ?? 0;
    const rawJobs = readOwnProp(data, "jobs");
    const batch = Array.isArray(rawJobs)
      ? rawJobs
          .map(parseWorkflowJob)
          .filter((j): j is WorkflowJobRecord => j !== null)
      : [];
    jobs.push(...batch);
    if (batch.length < 100 || (totalCount > 0 && jobs.length >= totalCount)) {
      break;
    }
  }
  return jobs;
}

// ---------- CLI Entrypoints ----------

function loadArtifactsFromDir(dir: string): {
  planMeta: ShadowPlanMeta | null;
  planEdnGzBytes: Uint8Array | null;
  shardBundles: { artifactName: string; bundle: ShardEvidenceBundle }[];
} {
  let planMeta: ShadowPlanMeta | null = null;
  let planEdnGzBytes: Uint8Array | null = null;
  const shardBundles: { artifactName: string; bundle: ShardEvidenceBundle }[] =
    [];
  if (!dir || !existsSync(dir)) {
    return { planMeta, planEdnGzBytes, shardBundles };
  }

  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      const metaPath = join(full, "shadow-plan-meta.json");
      if (existsSync(metaPath)) {
        try {
          // Schema and identity fields are validated in verifyShadowPlan.
          planMeta = JSON.parse(
            readFileSync(metaPath, "utf8"),
          ) as ShadowPlanMeta;
        } catch {
          planMeta = null;
        }
      }
      const ednPath = join(full, "plan.edn.gz");
      if (existsSync(ednPath)) {
        planEdnGzBytes = new Uint8Array(readFileSync(ednPath));
      }
      const shardPath = join(full, "shard-evidence.json.gz");
      if (existsSync(shardPath)) {
        try {
          // Schema and identity fields are validated in bundleIdentityMatches.
          const bundle = JSON.parse(
            gunzipSync(new Uint8Array(readFileSync(shardPath))).toString(
              "utf8",
            ),
          ) as ShardEvidenceBundle;
          const collectTimingPath = join(full, "collect-timing.json");
          if (existsSync(collectTimingPath)) {
            const timingRaw: unknown = JSON.parse(
              readFileSync(collectTimingPath, "utf8"),
            );
            const totalVal = readNumberProp(timingRaw, "total_collect_ms");
            if (totalVal !== null && Number.isInteger(totalVal)) {
              bundle.timings_ms.total_collect_ms = totalVal;
            }
          }
          shardBundles.push({ artifactName: entry.name, bundle });
        } catch {
          shardBundles.push({
            artifactName: entry.name,
            bundle: {
              // Marker bundle with integrity_ok=false so corrupt gzip is never silently dropped.
              schema: 1,
              identity: {
                repository: "",
                run_id: "",
                attempt: 0,
                base: "",
                tested: "",
                job_id: "",
                job_name: "",
                suite: "backend",
                version: "",
                shard: "",
                shard_slug: "",
                test_suite: "",
              },
              configuration: null,
              raw_test_outcome: "",
              incomplete: true,
              configured_enforce_quarantine: false,
              integrity_ok: false,
              unknown_reasons: ["corrupt-shard-bundle"],
              discovery: {
                ok: false,
                discovered_count: 0,
                unique_count: 0,
                discovery_write_ms: null,
                ordered_ids: [],
              },
              hawk_summary: null,
              junit: {
                ok: false,
                xml_file_count: 0,
                executed_var_count: 0,
                pass_assertions: 0,
                failure_elements: 0,
                error_elements: 0,
                failing_var_testcases: [],
                executed_testcases: [],
                varless_errors: [],
                unattributed_missing_executions_count: 0,
                unattributed_missing_executions: [],
              },
              quarantine: { status: "unknown", verdict: null },
              timings_ms: {
                discovery_write_ms: null,
                bun_setup_ms: 0,
                parse_ms: 0,
              },
            },
          });
        }
      }
    } else if (entry.isFile()) {
      if (entry.name === "shadow-plan-meta.json") {
        // Schema and identity fields are validated in verifyShadowPlan.
        planMeta = JSON.parse(readFileSync(full, "utf8")) as ShadowPlanMeta;
      } else if (entry.name === "plan.edn.gz") {
        planEdnGzBytes = new Uint8Array(readFileSync(full));
      } else if (entry.name === "shard-evidence.json.gz") {
        // Schema and identity fields are validated in bundleIdentityMatches.
        const bundle = JSON.parse(
          gunzipSync(new Uint8Array(readFileSync(full))).toString("utf8"),
        ) as ShardEvidenceBundle;
        shardBundles.push({ artifactName: basename(dir), bundle });
      }
    }
  }
  return { planMeta, planEdnGzBytes, shardBundles };
}

async function runMode(): Promise<void> {
  const env = process.env;
  const repository = env.GITHUB_REPOSITORY || "";
  const runId = env.GITHUB_RUN_ID || "";
  const attempt = Number.parseInt(env.GITHUB_RUN_ATTEMPT || "1", 10) || 1;
  const base = env.BACKEND_SHADOW_BASE || "";
  const tested = env.GITHUB_SHA || "";
  const token = env.GH_TOKEN || env.GITHUB_TOKEN || "";
  const artifactsDir = env.BACKEND_SHADOW_ARTIFACTS_DIR || "";
  const outDir =
    env.BACKEND_SHADOW_RECONCILE_OUT_DIR ||
    join(env.RUNNER_TEMP || "/tmp", "backend-shadow-reconcile");

  const identity = { repository, run_id: runId, attempt, base, tested };
  const { planMeta, planEdnGzBytes, shardBundles } =
    loadArtifactsFromDir(artifactsDir);
  const plan = verifyShadowPlan({
    expectedIdentity: identity,
    producerPlanStatus: env.BACKEND_SHADOW_PLAN_STATUS || "",
    producerPlanDigest: env.BACKEND_SHADOW_PLAN_DIGEST || "",
    meta: planMeta,
    planEdnGzBytes,
  });

  let jobs: WorkflowJobRecord[] = [];
  if (
    env.BACKEND_SHADOW_JOBS_FILE &&
    existsSync(env.BACKEND_SHADOW_JOBS_FILE)
  ) {
    // Test fixture file supplying GitHub Actions jobs array.
    jobs = JSON.parse(
      readFileSync(env.BACKEND_SHADOW_JOBS_FILE, "utf8"),
    ) as WorkflowJobRecord[];
  } else if (repository && runId && token) {
    jobs = await fetchAttemptJobs(repository, runId, attempt, token);
  }

  const report = reconcileRun({
    identity,
    plan,
    jobs,
    shardBundles,
    backendTestsResult: env.BACKEND_TESTS_RESULT || null,
    appDbTestsResult: env.APP_DB_TESTS_RESULT || null,
    appDbSnapshotDrift: env.APP_DB_SNAPSHOT_DRIFT === "true",
  });

  mkdirSync(outDir, { recursive: true });
  writeFileSync(
    join(outDir, "reconcile-report.json.gz"),
    new Uint8Array(gzipSync(JSON.stringify(report))),
  );
  writeFileSync(
    join(outDir, "reconcile-summary.json"),
    `${JSON.stringify(
      {
        schema: report.schema,
        identity: report.identity,
        plan_status: report.plan.status,
        plan_sha256: report.plan.plan_sha256,
        suite_results: report.suite_results,
        summary: report.summary,
      },
      null,
      2,
    )}\n`,
  );

  console.log(
    JSON.stringify({
      event: "backend-shadow-reconcile",
      run_id: runId,
      attempt,
      plan_status: report.plan.status,
      expected_in_scope: report.summary.expected_in_scope_shards,
      reconciled: report.summary.reconciled_shards,
      predicted_omission_shards: report.summary.predicted_omission_shards,
      total_predicted_omissions: report.summary.total_predicted_omissions,
      unquarantined_predicted_omissions:
        report.summary.total_unquarantined_predicted_omissions,
      unknown_shards: report.summary.unknown_shards,
      out_of_scope_shards: report.summary.out_of_scope_shards,
      be_tests_result: report.suite_results.be_tests_result_job_conclusion,
      app_db_tests_result:
        report.suite_results.app_db_tests_result_job_conclusion,
    }),
  );
}

type WorkflowRunSummary = {
  id: number;
  head_sha: string;
  head_branch: string | null;
  head_owner: string | null;
  conclusion: string | null;
  created_at: string | null;
  updated_at: string | null;
  pull_requests: unknown;
};

function parseWorkflowRunSummary(item: unknown): WorkflowRunSummary | null {
  const id = readNumberProp(item, "id");
  const headSha = readStringProp(item, "head_sha");
  if (id === null || headSha === null) {
    return null;
  }
  const headRepo = readOwnProp(item, "head_repository");
  const headOwner = readStringProp(readOwnProp(headRepo, "owner"), "login");
  return {
    id,
    head_sha: headSha,
    head_branch: readStringProp(item, "head_branch"),
    head_owner: headOwner,
    conclusion: readStringProp(item, "conclusion"),
    created_at: readStringProp(item, "created_at"),
    updated_at: readStringProp(item, "updated_at"),
    pull_requests: readOwnProp(item, "pull_requests"),
  };
}

async function fetchRunsInWindow(
  repository: string,
  workflowFile: string,
  window: TimeWindow,
  token: string,
): Promise<WorkflowRunSummary[]> {
  const createdRange = encodeURIComponent(
    `${window.startIso}..${window.endIso}`,
  );
  const firstUrl = `https://api.github.com/repos/${repository}/actions/workflows/${workflowFile}/runs?event=pull_request&created=${createdRange}&per_page=100&page=1`;
  const firstRaw = await ghApiJson(firstUrl, token);
  const totalCount = readNumberProp(firstRaw, "total_count") ?? 0;
  const firstList = readOwnProp(firstRaw, "workflow_runs");

  // Subdivide window recursively if approaching GitHub's 1,000-result search cap.
  const spanMs = Date.parse(window.endIso) - Date.parse(window.startIso);
  if (totalCount >= 900 && spanMs > 60_000) {
    const midIso = new Date(
      Date.parse(window.startIso) + Math.floor(spanMs / 2),
    ).toISOString();
    const left = await fetchRunsInWindow(
      repository,
      workflowFile,
      { startIso: window.startIso, endIso: midIso },
      token,
    );
    const right = await fetchRunsInWindow(
      repository,
      workflowFile,
      { startIso: midIso, endIso: window.endIso },
      token,
    );
    return [...left, ...right];
  }

  const runs: WorkflowRunSummary[] = Array.isArray(firstList)
    ? firstList
        .map(parseWorkflowRunSummary)
        .filter((r): r is WorkflowRunSummary => r !== null)
    : [];
  for (let page = 2; page <= 10 && runs.length < totalCount; page += 1) {
    const url = `https://api.github.com/repos/${repository}/actions/workflows/${workflowFile}/runs?event=pull_request&created=${createdRange}&per_page=100&page=${page}`;
    const nextRaw = await ghApiJson(url, token);
    const nextList = readOwnProp(nextRaw, "workflow_runs");
    const batch = Array.isArray(nextList)
      ? nextList
          .map(parseWorkflowRunSummary)
          .filter((r): r is WorkflowRunSummary => r !== null)
      : [];
    if (batch.length === 0) {
      break;
    }
    runs.push(...batch);
  }
  return runs;
}

type ArtifactListingEntry = {
  id: number;
  name: string;
  expired: boolean;
  archive_download_url: string;
};

function parseArtifactEntry(item: unknown): ArtifactListingEntry | null {
  const id = readNumberProp(item, "id");
  const name = readStringProp(item, "name");
  const expired = readBoolProp(item, "expired");
  const url = readStringProp(item, "archive_download_url");
  if (id === null || name === null || expired === null || url === null) {
    return null;
  }
  return { id, name, expired, archive_download_url: url };
}

async function fetchRunArtifacts(
  repository: string,
  runId: number,
  token: string,
): Promise<ArtifactListingEntry[]> {
  const artifacts: ArtifactListingEntry[] = [];
  for (let page = 1; page <= 20; page += 1) {
    const url = `https://api.github.com/repos/${repository}/actions/runs/${runId}/artifacts?per_page=100&page=${page}`;
    const data = await ghApiJson(url, token);
    const totalCount = readNumberProp(data, "total_count") ?? 0;
    const rawList = readOwnProp(data, "artifacts");
    const batch = Array.isArray(rawList)
      ? rawList
          .map(parseArtifactEntry)
          .filter((a): a is ArtifactListingEntry => a !== null)
      : [];
    artifacts.push(...batch);
    if (
      batch.length < 100 ||
      (totalCount > 0 && artifacts.length >= totalCount)
    ) {
      break;
    }
  }
  return artifacts;
}

async function downloadJsonFromArtifact(
  downloadUrl: string,
  expectedFile: string,
  token: string,
): Promise<unknown> {
  const dir = mkdtempSync(join(tmpdir(), "shadow-inv-art-"));
  try {
    // Propagates transient/rate-limit errors so inventory never checkpoints failed downloads as missing.
    const res = await fetchWithRateLimit(downloadUrl, token, {
      timeoutMs: 30_000,
      redirect: "follow",
    });
    const zipPath = join(dir, "artifact.zip");
    writeFileSync(zipPath, new Uint8Array(await res.arrayBuffer()));
    const extracted = join(dir, "out");
    mkdirSync(extracted, { recursive: true });
    const unzip = spawnSync("unzip", ["-qq", "-o", zipPath, "-d", extracted]);
    if (unzip.status !== 0) {
      return null;
    }
    const target = join(extracted, expectedFile);
    if (!existsSync(target)) {
      return null;
    }
    return JSON.parse(readFileSync(target, "utf8"));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function readLocalJson(path: string): unknown {
  if (!existsSync(path)) {
    return null;
  }
  try {
    return JSON.parse(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

function asShadowPlanMeta(raw: unknown): ShadowPlanMeta | null {
  if (
    readNumberProp(raw, "schema") !== 1 ||
    readStringProp(raw, "status") === null ||
    !readOwnProp(raw, "identity")
  ) {
    return null;
  }
  // Checked for schema/status/identity; buildInventoryAttemptRecord validates exact repository/run_id/attempt.
  return raw as ShadowPlanMeta;
}

function asReconcileSummary(raw: unknown): ReconcileSummaryFile | null {
  if (
    readNumberProp(raw, "schema") !== 1 ||
    readStringProp(raw, "plan_status") === null ||
    !readOwnProp(raw, "identity") ||
    !readOwnProp(raw, "summary")
  ) {
    return null;
  }
  // Checked for schema/plan_status/identity/summary; buildInventoryAttemptRecord validates exact identity.
  return raw as ReconcileSummaryFile;
}

async function resolvePrState(opts: {
  repository: string;
  run: WorkflowRunSummary;
  token: string;
  prCache: Map<number, { state: string | null; merged: boolean | null }>;
}): Promise<{
  number: number | null;
  state: string | null;
  merged: boolean | null;
}> {
  const { repository, run, token, prCache } = opts;
  const directNum = extractRunPrNumber(run.pull_requests);
  if (directNum !== null) {
    const cached = prCache.get(directNum);
    if (cached) {
      return { number: directNum, ...cached };
    }
    const prRaw = await ghApiJson(
      `https://api.github.com/repos/${repository}/pulls/${directNum}`,
      token,
    );
    const info = {
      state: readStringProp(prRaw, "state"),
      merged: readBoolProp(prRaw, "merged"),
    };
    prCache.set(directNum, info);
    return { number: directNum, ...info };
  }

  // Recover closed/unmerged PRs via head branch (`state=all`) + commit membership verification.
  const candidates: CommitPullRecord[] = [];
  if (run.head_branch) {
    const owner = run.head_owner || repository.split("/")[0];
    const headQuery = encodeURIComponent(`${owner}:${run.head_branch}`);
    const branchRaw = await ghApiJson(
      `https://api.github.com/repos/${repository}/pulls?state=all&head=${headQuery}&per_page=100`,
      token,
    );
    if (Array.isArray(branchRaw)) {
      for (const item of branchRaw) {
        const parsed = parseCommitPullRecord(item);
        if (parsed) {
          candidates.push(parsed);
        }
      }
    }
  }
  if (candidates.length === 0 && run.head_sha) {
    const commitRaw = await ghApiJson(
      `https://api.github.com/repos/${repository}/commits/${run.head_sha}/pulls`,
      token,
    );
    if (Array.isArray(commitRaw)) {
      for (const item of commitRaw) {
        const parsed = parseCommitPullRecord(item);
        if (parsed) {
          candidates.push(parsed);
        }
      }
    }
  }

  const directMatch = selectUniquePrForHeadSha(candidates, run.head_sha);
  if (directMatch) {
    prCache.set(directMatch.number, {
      state: directMatch.state,
      merged: directMatch.merged,
    });
    return directMatch;
  }

  // Verify non-tip commit membership when head_sha is an older push of a closed/rebased branch PR.
  const memberSet = new Set<number>();
  for (const pr of candidates) {
    const commitsRaw = await ghApiJson(
      `https://api.github.com/repos/${repository}/pulls/${pr.number}/commits?per_page=100`,
      token,
    );
    if (
      Array.isArray(commitsRaw) &&
      commitsRaw.some((c) => readStringProp(c, "sha") === run.head_sha)
    ) {
      memberSet.add(pr.number);
    }
  }
  const verified = selectUniquePrForHeadSha(
    candidates,
    run.head_sha,
    memberSet,
  );
  if (!verified) {
    return { number: null, state: null, merged: null };
  }
  prCache.set(verified.number, {
    state: verified.state,
    merged: verified.merged,
  });
  return verified;
}

async function inventoryMode(args: string[]): Promise<void> {
  const getArg = (flag: string): string => {
    const idx = args.indexOf(flag);
    return idx >= 0 && idx + 1 < args.length ? args[idx + 1] : "";
  };
  const repository =
    getArg("--repo") || process.env.GITHUB_REPOSITORY || "metabase/metabase";
  const workflow = getArg("--workflow") || "run-tests.yml";
  const since = getArg("--since");
  const until = getArg("--until");
  const out = getArg("--out");
  const artifactsRoot = getArg("--artifacts-root");
  const checkpointPath =
    getArg("--checkpoint") || (out ? `${out}.checkpoint.jsonl` : "");
  const token = process.env.GH_TOKEN || process.env.GITHUB_TOKEN || "";
  if (!since || !until || !token) {
    throw new Error(
      "inventory mode requires --since <iso> --until <iso> and GH_TOKEN",
    );
  }

  const windows = splitDateWindows(since, until, 6);
  const byRunId = new Map<number, WorkflowRunSummary>();
  for (const w of windows) {
    for (const run of await fetchRunsInWindow(repository, workflow, w, token)) {
      byRunId.set(run.id, run);
    }
  }

  const completed = loadCheckpointRecords(checkpointPath);
  const prCache = new Map<
    number,
    { state: string | null; merged: boolean | null }
  >();
  const attempts: InventoryAttemptRecord[] = [];
  for (const [runId, run] of [...byRunId.entries()].sort(
    (a, b) => a[0] - b[0],
  )) {
    const existing = completed.get(runId);
    if (existing && canReuseImmutableAttempt1(existing)) {
      // Reuse immutable attempt-1 evidence while refreshing mutable latest conclusion and open PR state.
      let refreshedPr = {
        number: existing.pr_number,
        state: existing.pr_state,
        merged: existing.pr_merged,
      };
      if (existing.pr_state !== "closed") {
        refreshedPr = await resolvePrState({ repository, run, token, prCache });
      }
      const refreshed = refreshMutableInventoryFields(existing, {
        latestConclusion: run.conclusion,
        updatedAt: run.updated_at,
        prNumber: refreshedPr.number,
        prState: refreshedPr.state,
        prMerged: refreshedPr.merged,
      });
      attempts.push(refreshed);
      continue;
    }

    const attempt1Raw = await ghApiJson(
      `https://api.github.com/repos/${repository}/actions/runs/${runId}/attempts/1`,
      token,
    );
    const attempt1Status = readStringProp(attempt1Raw, "status");
    const attempt1Conclusion = readStringProp(attempt1Raw, "conclusion");
    const jobs = await fetchAttemptJobs(repository, String(runId), 1, token);
    const artifacts = await fetchRunArtifacts(repository, runId, token);
    const planArtifactName = `backend-shadow-plan-${runId}-attempt-1`;
    const reconcileArtifactName = `backend-shadow-reconcile-${runId}-attempt-1`;
    const planArtifact = artifacts.find(
      (a) => a.name === planArtifactName && !a.expired,
    );
    const reconcileArtifact = artifacts.find(
      (a) => a.name === reconcileArtifactName && !a.expired,
    );

    let planMeta: ShadowPlanMeta | null = null;
    let reconcileSummary: ReconcileSummaryFile | null = null;
    if (artifactsRoot) {
      planMeta = asShadowPlanMeta(
        readLocalJson(
          join(
            artifactsRoot,
            String(runId),
            planArtifactName,
            "shadow-plan-meta.json",
          ),
        ),
      );
      reconcileSummary = asReconcileSummary(
        readLocalJson(
          join(
            artifactsRoot,
            String(runId),
            reconcileArtifactName,
            "reconcile-summary.json",
          ),
        ),
      );
    } else {
      if (planArtifact) {
        planMeta = asShadowPlanMeta(
          await downloadJsonFromArtifact(
            planArtifact.archive_download_url,
            "shadow-plan-meta.json",
            token,
          ),
        );
      }
      if (reconcileArtifact) {
        reconcileSummary = asReconcileSummary(
          await downloadJsonFromArtifact(
            reconcileArtifact.archive_download_url,
            "reconcile-summary.json",
            token,
          ),
        );
      }
    }

    const prInfo = await resolvePrState({ repository, run, token, prCache });
    const record = buildInventoryAttemptRecord({
      repository,
      runId,
      headSha: run.head_sha,
      attempt1Status,
      attempt1Conclusion,
      latestConclusion: run.conclusion,
      prNumber: prInfo.number,
      prState: prInfo.state,
      prMerged: prInfo.merged,
      createdAt: run.created_at,
      updatedAt: run.updated_at,
      jobs,
      hasPlanArtifact: Boolean(planArtifact) || planMeta !== null,
      hasReconcileArtifact:
        Boolean(reconcileArtifact) || reconcileSummary !== null,
      planMeta,
      reconcileSummary,
    });
    if (canReuseImmutableAttempt1(record)) {
      appendCheckpointRecord(checkpointPath, record);
    }
    attempts.push(record);
  }

  const payload = {
    schema: 1,
    repository,
    workflow,
    since,
    until,
    total_attempts: attempts.length,
    attempts,
  };
  if (out) {
    writeFileSync(out, `${JSON.stringify(payload, null, 2)}\n`);
  } else {
    console.log(JSON.stringify(payload, null, 2));
  }
}

async function main(): Promise<void> {
  const args = process.argv.slice(2);
  const modeIdx = args.indexOf("--mode");
  const mode = modeIdx >= 0 ? args[modeIdx + 1] : "run";
  if (mode === "inventory") {
    await inventoryMode(args);
  } else {
    await runMode();
  }
}

// Bun sets import.meta.main at runtime; @types/node omits it.
if ((import.meta as ImportMeta & { main?: boolean }).main) {
  main().catch((err) => {
    console.error("[backend-shadow-reconcile]", err);
    process.exitCode = 1;
  });
}
