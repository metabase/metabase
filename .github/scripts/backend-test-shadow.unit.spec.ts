import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { gzipSync } from "node:zlib";

import { load as parseYaml } from "js-yaml";

import {
  collectShardEvidence,
  parseDiscoveryFile,
  parseHawkJunitXml,
  slugifyShard,
} from "./backend-test-shadow-collect.ts";
import {
  type ShadowPlanMeta,
  type WorkflowJobRecord,
  appendCheckpointRecord,
  buildInventoryAttemptRecord,
  canReuseImmutableAttempt1,
  classifyAttemptDenominator,
  computeRateLimitDelayMs,
  computeRunnerTelemetry,
  expectedShardContract,
  extractRunPrNumber,
  isAppDbSnapshotDriftJob,
  loadCheckpointRecords,
  parseEdn,
  parseSuiteJobName,
  reconcileRun,
  refreshMutableInventoryFields,
  selectUniquePrForHeadSha,
  splitDateWindows,
  validateShardContract,
  verifyShadowPlan,
} from "./backend-test-shadow-reconcile.ts";

const repoRoot = join(__dirname, "../..");
const shadowScript = join(__dirname, "backend-test-shadow.sh");

function readYaml<T>(relativePath: string): T {
  // Fixture loader parses trusted repo workflow YAML matching caller-specified type.
  return parseYaml(readFileSync(join(repoRoot, relativePath), "utf8")) as T;
}

function withTempDir<T>(fn: (dir: string) => T): T {
  const dir = mkdtempSync(join(tmpdir(), "backend-shadow-test-"));
  try {
    return fn(dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/**
 * Evaluates a GitHub Actions `if:` expression with real GitHub status-function semantics:
 * when an expression calls none of always()/success()/failure()/cancelled(), GitHub implicitly
 * prepends `success() &&`, which skips the step when the job already failed.
 */
function evalActionsIf(
  expr: string,
  jobStatus: "success" | "failure" | "cancelled",
  scope: Record<string, unknown>,
): boolean {
  const raw = expr
    .trim()
    .replace(/^\$\{\{|\}\}$/g, "")
    .trim()
    .replaceAll(
      "inputs.backend-shadow-capture",
      'inputs["backend-shadow-capture"]',
    )
    .replaceAll("matrix.job.snapshot-drift", 'matrix.job["snapshot-drift"]')
    .replaceAll("steps.shadow-headroom", 'steps["shadow-headroom"]')
    .replaceAll("steps.detect-shadow-bun", 'steps["detect-shadow-bun"]')
    .replaceAll("steps.collect-shadow", 'steps["collect-shadow"]');
  const hasStatusFn = /\b(?:always|success|failure|cancelled)\s*\(/.test(raw);
  const effective = hasStatusFn ? raw : `success() && (${raw})`;
  const fullScope: Record<string, unknown> = {
    always: () => true,
    success: () => jobStatus === "success",
    failure: () => jobStatus === "failure",
    cancelled: () => jobStatus === "cancelled",
    ...scope,
  };
  return Boolean(
    new Function(...Object.keys(fullScope), `return Boolean(${effective})`)(
      ...Object.values(fullScope),
    ),
  );
}

describe("backend shadow workflow safety and wiring", () => {
  type Step = {
    id?: string;
    name?: string;
    if?: string;
    uses?: string;
    run?: string;
    "continue-on-error"?: boolean;
    env?: Record<string, string>;
    with?: Record<string, string>;
  };
  type WorkflowDoc = {
    on?: {
      workflow_call?: {
        inputs?: Record<string, { type?: string; default?: unknown }>;
        outputs?: Record<string, { value?: string }>;
      };
    };
    jobs: Record<
      string,
      {
        needs?: string[];
        if?: string;
        permissions?: Record<string, string>;
        "runs-on"?: string;
        "continue-on-error"?: boolean;
        outputs?: Record<string, string>;
        strategy?: {
          matrix?: {
            "java-version"?: number[];
            job?: { name: string; "test-group-name"?: string }[];
          };
        };
        with?: Record<string, unknown>;
        steps?: Step[];
      }
    >;
  };

  const runTests = readYaml<WorkflowDoc>(".github/workflows/run-tests.yml");
  const staticViz = readYaml<WorkflowDoc>(".github/workflows/static-viz.yml");
  const backend = readYaml<WorkflowDoc>(".github/workflows/backend.yml");
  const appDb = readYaml<WorkflowDoc>(".github/workflows/app-db.yml");
  const quarantineGate = readYaml<{
    runs: { steps: Step[] };
  }>(".github/actions/quarantine-gate/action.yml");
  const testDriver = readYaml<{
    outputs?: Record<string, { value?: string }>;
  }>(".github/actions/test-driver/action.yml");
  const collectShadowAction = readYaml<{
    runs: { steps: Step[] };
  }>(".github/actions/collect-backend-shadow/action.yml");

  it("keeps static-viz untouched, keeps active narrowing disabled, and adds zero needs barriers to test suites", () => {
    expect(JSON.stringify(staticViz)).not.toContain("shadow");
    expect(runTests.jobs["backend-tests"].needs).toEqual([
      "gate",
      "static-viz",
      "runners",
    ]);
    expect(runTests.jobs["app-db-tests"].needs).toEqual([
      "gate",
      "static-viz",
      "runners",
    ]);
    expect(
      String(runTests.jobs["static-viz"].with?.["backend-selection-base"]),
    ).toContain("false &&");
    expect(runTests.jobs["backend-shadow-plan"].permissions).toEqual({
      contents: "read",
    });
    expect(runTests.jobs["backend-shadow-plan"]["runs-on"]).toContain(
      "run-tests - backend-shadow-plan",
    );
    expect(runTests.jobs["backend-shadow-reconcile"].permissions).toEqual({
      contents: "read",
      actions: "read",
    });
    expect(
      String(runTests.jobs["backend-tests"].with?.["backend-shadow-capture"]),
    ).not.toContain("cancelled()");

    const reconcileSteps =
      runTests.jobs["backend-shadow-reconcile"].steps ?? [];
    expect(reconcileSteps[0].uses).toContain("useblacksmith/checkout");
    const reconcileStep = reconcileSteps.find((s) => s.id === "reconcile");
    expect(reconcileStep?.env?.GH_TOKEN).toBe("${{ github.token }}");
    expect(reconcileStep?.env?.BACKEND_SHADOW_PLAN_DIGEST).toBe(
      "${{ needs.backend-shadow-plan.outputs.plan-digest }}",
    );
  });

  it("declares boolean shadow capture inputs and exposes app-db snapshot-drift via jobs context", () => {
    for (const wf of [backend, appDb]) {
      expect(wf.on?.workflow_call?.inputs?.["backend-shadow-capture"]).toEqual({
        type: "boolean",
        default: false,
      });
      expect(wf.on?.workflow_call?.inputs?.["backend-shadow-base"]).toEqual({
        type: "string",
        default: "",
      });
    }
    expect(appDb.on?.workflow_call?.outputs?.["snapshot-drift"]?.value).toBe(
      "${{ jobs.app-db-matrix.outputs.snapshot-drift == 'true' }}",
    );
    expect(appDb.jobs["app-db-matrix"].outputs?.["snapshot-drift"]).toBe(
      "${{ steps.versions.outputs.snapshot-drift }}",
    );
    expect(testDriver.outputs?.incomplete?.value).toBe(
      "${{ steps.run-test.outputs.incomplete }}",
    );
  });

  it("executes the full caller-to-composite chain across green, enforcing failure, incomplete run, cancelled, low-headroom, and snapshot-drift states", () => {
    const backendCaller = (backend.jobs["be-tests"].steps ?? []).find(
      (s) => s.uses === "./.github/actions/collect-backend-shadow",
    );
    const appDbCaller = (appDb.jobs["be-tests-mariadb"].steps ?? []).find(
      (s) => s.uses === "./.github/actions/collect-backend-shadow",
    );
    expect(backendCaller?.["continue-on-error"]).toBe(true);
    expect(appDbCaller?.["continue-on-error"]).toBe(true);

    const innerSteps = collectShadowAction.runs.steps;
    expect(innerSteps).toHaveLength(5);
    expect(innerSteps.every((s) => s["continue-on-error"] === true)).toBe(true);
    expect(
      innerSteps.find((s) => s.id === "shadow-headroom")?.env?.GH_TOKEN,
    ).toBe("${{ github.token }}");

    function traceChain(opts: {
      callerIf: string;
      jobStatus: "success" | "failure" | "cancelled";
      capture?: boolean;
      snapshotDrift?: string;
      headroomProceed?: string;
      bunPresent?: string;
      bundlePath?: string;
    }) {
      const scope = {
        inputs: { "backend-shadow-capture": opts.capture ?? true },
        github: { run_attempt: "1", event: { inputs: { tests: "" } } },
        matrix: { job: { "snapshot-drift": opts.snapshotDrift ?? "false" } },
        steps: {
          "shadow-headroom": {
            outputs: { proceed: opts.headroomProceed ?? "true" },
          },
          "detect-shadow-bun": {
            outputs: { present: opts.bunPresent ?? "false" },
          },
          "collect-shadow": {
            outputs: {
              bundle: opts.bundlePath ?? "/tmp/shard-evidence.json.gz",
            },
          },
        },
      };
      const callerRuns = evalActionsIf(opts.callerIf, opts.jobStatus, scope);
      if (!callerRuns) {
        const ranSteps: string[] = [];
        return { callerRuns: false, ranSteps };
      }
      const ranSteps = innerSteps
        .filter((step) => evalActionsIf(step.if ?? "", opts.jobStatus, scope))
        .map((step) => step.name ?? step.id ?? "");
      return { callerRuns: true, ranSteps };
    }

    // 1. Green backend shard without Bun -> runs all 5 steps including Setup Bun
    expect(
      traceChain({
        callerIf: backendCaller?.if ?? "",
        jobStatus: "success",
        bunPresent: "false",
      }),
    ).toEqual({
      callerRuns: true,
      ranSteps: [
        "Check shadow headroom",
        "Detect Bun for shadow collection",
        "Setup Bun for shadow collection",
        "Collect shadow shard evidence",
        "Upload shadow shard evidence",
      ],
    });

    // 2. Enforcing quarantine failure (jobStatus=failure, Bun already present) -> STILL collects and uploads!
    expect(
      traceChain({
        callerIf: appDbCaller?.if ?? "",
        jobStatus: "failure",
        bunPresent: "true",
      }),
    ).toEqual({
      callerRuns: true,
      ranSteps: [
        "Check shadow headroom",
        "Detect Bun for shadow collection",
        "Collect shadow shard evidence",
        "Upload shadow shard evidence",
      ],
    });

    // 3. Cancelled job -> skips completely
    expect(
      traceChain({
        callerIf: appDbCaller?.if ?? "",
        jobStatus: "cancelled",
      }),
    ).toEqual({ callerRuns: false, ranSteps: [] });

    // 4. Low headroom -> runs headroom only, skips Bun setup, collect, and upload
    expect(
      traceChain({
        callerIf: backendCaller?.if ?? "",
        jobStatus: "failure",
        headroomProceed: "false",
      }),
    ).toEqual({
      callerRuns: true,
      ranSteps: ["Check shadow headroom"],
    });

    // 5. App-DB snapshot-drift leg -> skips shadow capture completely
    expect(
      traceChain({
        callerIf: appDbCaller?.if ?? "",
        jobStatus: "success",
        snapshotDrift: "true",
      }),
    ).toEqual({ callerRuns: false, ranSteps: [] });

    // 6. Incomplete-run propagation: evaluate actual quarantine-gate `if:` and actual app-db.yml -> collect-backend-shadow env mapping
    const incompleteStep = quarantineGate.runs.steps[0];
    const incompleteIfExpr = (incompleteStep.if ?? "").replaceAll(
      "inputs.incomplete-run",
      'inputs["incomplete-run"]',
    );
    expect(
      evalActionsIf(incompleteIfExpr, "success", {
        inputs: { "incomplete-run": "true" },
      }),
    ).toBe(true);
    expect(
      evalActionsIf(incompleteIfExpr, "success", {
        inputs: { "incomplete-run": "false" },
      }),
    ).toBe(false);

    const resolveExpr = (
      template: string,
      values: Record<string, string>,
    ): string =>
      template.replace(
        /\$\{\{\s*(.*?)\s*\}\}/g,
        (_, key: string) => values[key] ?? "",
      );

    const resolvedCallerIncomplete = resolveExpr(
      appDbCaller?.with?.incomplete ?? "",
      { "steps.test-driver.outputs.incomplete": "true" },
    );
    const resolvedCallerOutcome = resolveExpr(
      appDbCaller?.with?.["test-outcome"] ?? "",
      { "steps.test-driver.outputs.test-outcome": "failure" },
    );
    expect(backendCaller?.with?.incomplete).toBe(
      "${{ steps.run-java-tests.outputs.incomplete }}",
    );

    const collectStep = innerSteps.find((s) => s.id === "collect-shadow");
    const resolvedEnvIncomplete = resolveExpr(
      collectStep?.env?.BACKEND_SHADOW_INCOMPLETE ?? "",
      { "inputs.incomplete": resolvedCallerIncomplete },
    );
    const resolvedEnvOutcome = resolveExpr(
      collectStep?.env?.BACKEND_SHADOW_TEST_OUTCOME ?? "",
      { "inputs.test-outcome": resolvedCallerOutcome },
    );
    expect(resolvedEnvIncomplete).toBe("true");
    expect(resolvedEnvOutcome).toBe("failure");

    expect(
      traceChain({
        callerIf: appDbCaller?.if ?? "",
        jobStatus: "failure",
        bunPresent: "true",
      }),
    ).toEqual({
      callerRuns: true,
      ranSteps: [
        "Check shadow headroom",
        "Detect Bun for shadow collection",
        "Collect shadow shard evidence",
        "Upload shadow shard evidence",
      ],
    });
    withTempDir((dir) => {
      const qPath = join(dir, "quarantine.json");
      const gateRes = spawnSync(
        "bash",
        ["-euo", "pipefail", "-c", incompleteStep.run ?? ""],
        {
          env: {
            ...process.env,
            CI_CONDUCTOR_TEST_SUITE: "be-tests-mysql-9-ee",
            CONFIGURE_ENFORCE: "true",
            CI_CONDUCTOR_QUARANTINE_REPORT_PATH: qPath,
          },
          encoding: "utf8",
        },
      );
      expect(gateRes.status).toBe(1);
      const discPath = join(dir, "discovered.txt");
      writeFileSync(
        discPath,
        `${JSON.stringify({
          schema: 1,
          configuration: {
            only: "enterprise/backend/test",
            "exclude-tags": [
              "mb/driver-tests",
              "mb/transforms-python-test",
              "mb/old-migrations-test",
            ],
          },
          discovered_count: 1,
          unique_count: 1,
        })}\nmetabase.a-test/t1\n`,
      );
      const incompleteBundle = collectShardEvidence({
        junitDir: join(dir, "empty-junit"),
        discoveryPath: discPath,
        quarantineReportPath: qPath,
        repository: "metabase/metabase",
        runId: "12345",
        attempt: 1,
        base: "a".repeat(40),
        tested: "b".repeat(40),
        jobId: "55",
        jobName: "MySQL 9 Enterprise Tests",
        suite: "app-db",
        version: "be-tests-mysql-9-ee",
        shard: "Enterprise Tests",
        testSuite: "be-tests-mysql-9-ee",
        rawTestOutcome: resolvedEnvOutcome,
        incomplete: resolvedEnvIncomplete === "true",
        configuredEnforceQuarantine: true,
      });
      expect(incompleteBundle.incomplete).toBe(true);
      expect(incompleteBundle.integrity_ok).toBe(false);
      expect(incompleteBundle.quarantine.status).toBe("incomplete-run");
      expect(incompleteBundle.unknown_reasons).toContain("incomplete-test-run");
      const rec = reconcileRun({
        identity: {
          repository: "metabase/metabase",
          run_id: "12345",
          attempt: 1,
          base: "a".repeat(40),
          tested: "b".repeat(40),
        },
        plan: {
          status: "planned",
          affected_namespaces: ["metabase.a-test"],
          plan_sha256: "f".repeat(64),
          fallback_reason: null,
          errors: [],
          timings_ms: null,
        },
        jobs: [
          {
            id: 55,
            name: "app-db-tests / MySQL 9 Enterprise Tests",
            status: "completed",
            conclusion: "failure",
          },
        ],
        shardBundles: [
          {
            artifactName:
              "backend-shadow-shard-12345-attempt-1-app-db-be-tests-mysql-9-ee-enterprise-tests",
            bundle: incompleteBundle,
          },
        ],
        backendTestsResult: "success",
        appDbTestsResult: "failure",
        appDbSnapshotDrift: false,
      });
      expect(rec.shards[0].reconciliation_status).toBe("unknown");
      expect(rec.shards[0].unknown_reasons).toContain("incomplete-test-run");
      expect(rec.shards[0].quarantine.status).toBe("incomplete-run");
    });
  });

  it("writes an incomplete-run quarantine verdict JSON before exiting 1 in quarantine-gate", () => {
    withTempDir((dir) => {
      const step = quarantineGate.runs.steps[0];
      const reportPath = join(dir, "nested", "quarantine.json");
      const res = spawnSync(
        "bash",
        ["-euo", "pipefail", "-c", step.run ?? ""],
        {
          env: {
            ...process.env,
            CI_CONDUCTOR_TEST_SUITE: "be-tests-mysql-9-ee",
            CONFIGURE_ENFORCE: "true",
            CI_CONDUCTOR_QUARANTINE_REPORT_PATH: reportPath,
          },
          encoding: "utf8",
        },
      );
      expect(res.status).toBe(1);
      expect(JSON.parse(readFileSync(reportPath, "utf8"))).toEqual({
        schema: 1,
        status: "incomplete-run",
        suite: "be-tests-mysql-9-ee",
        configured_enforce: true,
        dry_run: false,
        should_fail: true,
        enforced: true,
        inconclusive: false,
        reason: "incomplete test run",
        suite_exempt_glob: null,
        quarantined: [],
        unquarantined: [],
      });
    });
  });

  it("generates unique shard artifact keys by evaluating the actual composite action template against real workflow matrices", () => {
    const uploadStep = collectShadowAction.runs.steps.find((s) =>
      (s.uses ?? "").startsWith("actions/upload-artifact"),
    );
    const nameTemplate = uploadStep?.with?.name ?? "";
    expect(nameTemplate).toContain("backend-shadow-shard-");

    function formatArtifactName(vars: {
      suite: string;
      version: string;
      artifactShardKey?: string;
      shardSlug: string;
    }): string {
      return nameTemplate
        .replace("${{ github.run_id }}", "100")
        .replace("${{ github.run_attempt }}", "1")
        .replace("${{ inputs.suite }}", vars.suite)
        .replace("${{ inputs.version }}", vars.version)
        .replace(
          "${{ inputs.artifact-shard-key || steps.collect-shadow.outputs.shard-slug }}",
          vars.artifactShardKey || vars.shardSlug,
        );
    }

    const keys = new Set<string>();
    const beMatrix = backend.jobs["be-tests"].strategy?.matrix;
    for (const javaVersion of beMatrix?.["java-version"] ?? []) {
      for (const job of beMatrix?.job ?? []) {
        const group = job["test-group-name"] ?? "";
        const key = formatArtifactName({
          suite: "backend",
          version: `java-${javaVersion}`,
          artifactShardKey: group,
          shardSlug: slugifyShard(group),
        });
        expect(keys.has(key)).toBe(false);
        keys.add(key);
        expect(
          expectedShardContract(
            `backend-tests / Java ${javaVersion} ${job.name}`,
          ),
        ).not.toBeNull();
      }
    }

    // Evaluate app-db-matrix JS script directly with RUN_ALL=true to obtain all 6 versions × 5 shards.
    const matrixScript =
      appDb.jobs["app-db-matrix"].steps?.[0].with?.script ?? "";
    const outputs: Record<string, string> = {};
    new Function("core", "process", matrixScript)(
      {
        info: () => {},
        setOutput: (k: string, v: string) => {
          outputs[k] = v;
        },
      },
      { env: { RUN_ALL: "true", MATCHED_FILTERS: "[]" } },
    );
    const parseMatrixList = <T>(raw: string): T[] =>
      // app-db-matrix script outputs JSON arrays matching app-db.yml matrix definitions.
      JSON.parse(raw) as T[];
    const shards = parseMatrixList<{ name: string }>(outputs.shards);
    const versions = [
      ...parseMatrixList<{ name: string; "junit-name": string }>(
        outputs.mariadb,
      ),
      ...parseMatrixList<{ name: string; "junit-name": string }>(outputs.mysql),
      ...parseMatrixList<{ name: string; "junit-name": string }>(
        outputs.postgres,
      ),
    ];
    for (const v of versions) {
      for (const s of shards) {
        const key = formatArtifactName({
          suite: "app-db",
          version: v["junit-name"],
          shardSlug: slugifyShard(s.name),
        });
        expect(keys.has(key)).toBe(false);
        keys.add(key);
        expect(
          expectedShardContract(`app-db-tests / ${v.name} ${s.name}`),
        ).not.toBeNull();
      }
    }
    expect(keys.size).toBe(35);
  });
});

describe("backend-test-shadow.sh prefilter and headroom", () => {
  function initRepo(dir: string) {
    const git = (...args: string[]) => {
      const r = spawnSync("git", args, {
        cwd: dir,
        encoding: "utf8",
        env: {
          ...process.env,
          GIT_AUTHOR_NAME: "Test",
          GIT_AUTHOR_EMAIL: "test@example.com",
          GIT_COMMITTER_NAME: "Test",
          GIT_COMMITTER_EMAIL: "test@example.com",
        },
      });
      if (r.status !== 0) {
        throw new Error(`git ${args.join(" ")}: ${r.stderr}`);
      }
      return r.stdout.trim();
    };
    git("init", "-b", "master");
    mkdirSync(join(dir, "test/metabase/app_db"), { recursive: true });
    mkdirSync(join(dir, "src/metabase"), { recursive: true });
    writeFileSync(
      join(dir, "test/metabase/app_db/snapshot_test.clj"),
      "(ns a)\n",
    );
    writeFileSync(join(dir, "src/metabase/core.clj"), "(ns b)\n");
    git("add", ".");
    git("commit", "-m", "base");
    const base = git("rev-parse", "HEAD");
    return { git, base };
  }

  function runShadow(
    cwd: string,
    runnerTemp: string,
    subcmd: string,
    env: Record<string, string>,
  ) {
    const outFile = join(
      runnerTemp,
      `gh-output-${Math.random().toString(16).slice(2)}.txt`,
    );
    writeFileSync(outFile, "");
    const res = spawnSync("bash", [shadowScript, subcmd], {
      cwd,
      env: {
        ...process.env,
        GITHUB_OUTPUT: outFile,
        RUNNER_TEMP: runnerTemp,
        ...env,
      },
      encoding: "utf8",
    });
    const outputs: Record<string, string> = {};
    for (const line of readFileSync(outFile, "utf8").split("\n")) {
      const idx = line.indexOf("=");
      if (idx > 0) {
        outputs[line.slice(0, idx)] = line.slice(idx + 1);
      }
    }
    return {
      status: res.status,
      stdout: res.stdout,
      stderr: res.stderr,
      outputs,
    };
  }

  it("handles NUL-delimited paths with spaces, fast-rejects non-tests, and records non-overlapping timings", () => {
    withTempDir((dir) => {
      const repoDir = join(dir, "repo");
      const tempDir = join(dir, "tmp");
      mkdirSync(repoDir, { recursive: true });
      mkdirSync(tempDir, { recursive: true });
      const { git, base } = initRepo(repoDir);

      writeFileSync(
        join(repoDir, "test/metabase/app_db/snapshot_test.clj"),
        "(ns a)\n;; edit\n",
      );
      git("add", ".");
      git("commit", "-m", "test edit");
      const tested1 = git("rev-parse", "HEAD");

      const r1 = runShadow(repoDir, tempDir, "prefilter", {
        BACKEND_SHADOW_BASE: base,
        GITHUB_SHA: tested1,
        GITHUB_REPOSITORY: "metabase/metabase",
        GITHUB_RUN_ID: "42",
        GITHUB_RUN_ATTEMPT: "1",
      });
      expect(r1.status).toBe(0);
      expect(r1.outputs.status).toBe("candidate");
      expect(r1.outputs.needs_clojure).toBe("true");
      expect(Number(r1.outputs.started_ms)).toBeGreaterThan(0);

      writeFileSync(
        join(repoDir, "src/metabase/file with spaces.clj"),
        "(ns s)\n",
      );
      git("add", ".");
      git("commit", "-m", "src edit");
      const tested2 = git("rev-parse", "HEAD");

      const r2 = runShadow(repoDir, tempDir, "prefilter", {
        BACKEND_SHADOW_BASE: base,
        GITHUB_SHA: tested2,
        GITHUB_REPOSITORY: "metabase/metabase",
        GITHUB_RUN_ID: "42",
        GITHUB_RUN_ATTEMPT: "1",
      });
      expect(r2.status).toBe(0);
      expect(r2.outputs.status).toBe("fast-rejected");
      expect(r2.outputs.needs_clojure).toBe("false");
      expect(r2.outputs.rejected_sample).toBe(
        "src/metabase/file with spaces.clj",
      );

      const p2 = runShadow(repoDir, tempDir, "produce", {
        BACKEND_SHADOW_BASE: base,
        GITHUB_SHA: tested2,
        GITHUB_REPOSITORY: "metabase/metabase",
        GITHUB_RUN_ID: "42",
        GITHUB_RUN_ATTEMPT: "1",
        PREFILTER_STATUS: r2.outputs.status,
        PREFILTER_NEEDS_CLOJURE: r2.outputs.needs_clojure,
        PREFILTER_REJECTED_SAMPLE: r2.outputs.rejected_sample,
        PREFILTER_FETCH_MS: r2.outputs.fetch_ms,
        PREFILTER_DIFF_MS: r2.outputs.diff_ms,
        PREFILTER_STARTED_MS: r2.outputs.started_ms,
        PREFILTER_DONE_MS: r2.outputs.done_ms,
      });
      expect(p2.status).toBe(0);
      expect(p2.outputs.status).toBe("fast-rejected");
      expect(p2.outputs.digest).toBe("");
      const metaRaw: unknown = JSON.parse(
        readFileSync(join(p2.outputs.dir, "shadow-plan-meta.json"), "utf8"),
      );
      // Plan producer wrote shadow-plan-meta.json immediately above; assert exact typed structure.
      const meta = metaRaw as ShadowPlanMeta & {
        timings_ms: { diff_ms: number; total_ms: number };
      };
      expect(meta.status).toBe("fast-rejected");
      expect(meta.rejected_sample).toBe("src/metabase/file with spaces.clj");
      expect(meta.timings_ms.total_ms).toBeGreaterThanOrEqual(
        meta.timings_ms.diff_ms,
      );
    });
  });

  it("enforces headroom reserve accurately", () => {
    withTempDir((dir) => {
      const now = Math.floor(Date.now() / 1000);
      const ok = runShadow(dir, dir, "headroom", {
        BACKEND_SHADOW_JOB_TIMEOUT_MIN: "40",
        BACKEND_SHADOW_JOB_STARTED: String(now - 600),
        JOB_ID: "",
        GH_TOKEN: "",
      });
      expect(ok.status).toBe(0);
      expect(ok.outputs.proceed).toBe("true");

      const low = runShadow(dir, dir, "headroom", {
        BACKEND_SHADOW_JOB_TIMEOUT_MIN: "40",
        BACKEND_SHADOW_JOB_STARTED: String(now - 2100),
        JOB_ID: "",
        GH_TOKEN: "",
      });
      expect(low.status).toBe(0);
      expect(low.outputs.proceed).toBe("false");
    });
  });
});

describe("backend-test-shadow-collect", () => {
  it("reconciles exact 4-way Hawk counters with multi-failure/error testcases, -> names, and var-less errors", () => {
    withTempDir((dir) => {
      const junitDir = join(dir, "junit");
      mkdirSync(junitDir, { recursive: true });
      const discoveryPath = join(dir, "discovered.txt");
      writeFileSync(
        discoveryPath,
        `${[
          JSON.stringify({
            schema: 1,
            configuration: {
              only: "enterprise/backend/test",
              "exclude-tags": [
                "mb/driver-tests",
                "mb/transforms-python-test",
                "mb/old-migrations-test",
              ],
            },
            discovered_count: 3,
            unique_count: 3,
          }),
          "metabase.a-test/cron->schedule-test",
          "metabase.a-test/multi-problem-test",
          "metabase.a-test/fixture-skipped-test",
        ].join("\n")}\n`,
      );
      writeFileSync(
        `${discoveryPath}.timing.json`,
        JSON.stringify({ discovery_write_ms: 17 }),
      );
      writeFileSync(
        join(junitDir, "metabase.a_test.xml"),
        `<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="metabase.a-test" tests="17" errors="1" failures="4">
  <testcase classname="metabase.a-test" name="cron->schedule-test" time="0.1" assertions="5"/>
  <testcase classname="metabase.a-test" name="multi-problem-test" time="0.2" assertions="12">
    <failure><![CDATA[f1 <testcase name="fake"/>]]></failure>
    <failure>f2</failure>
    <failure>f3</failure>
    <failure>f4</failure>
    <error type="java.lang.Exception">e1</error>
  </testcase>
</testsuite>`,
      );
      writeFileSync(
        join(junitDir, "mb_hawk_fixture_errors.metabase.b_test.xml"),
        `<testsuite name="mb.hawk.var-less-errors" tests="1" errors="1" failures="0">
  <testcase name="Fixture error in metabase.b-test"><error type="java.lang.RuntimeException">boom</error></testcase>
</testsuite>`,
      );
      writeFileSync(
        join(junitDir, "mb_hawk_summary.json"),
        JSON.stringify({ test: 2, pass: 12, fail: 4, error: 2 }),
      );
      const qPath = join(dir, "quarantine.json");
      writeFileSync(
        qPath,
        JSON.stringify({
          schema: 1,
          status: "evaluated",
          suite: "be-tests-mysql-9-ee",
          configured_enforce: true,
          dry_run: false,
          should_fail: true,
          enforced: true,
          inconclusive: false,
          reason: "1 of 1 failure(s) are NOT quarantined",
          suite_exempt_glob: null,
          quarantined: [],
          unquarantined: [
            {
              file_path: "",
              test_path: "metabase.a-test",
              test_name: "multi-problem-test",
            },
          ],
        }),
      );

      const bundle = collectShardEvidence({
        junitDir,
        discoveryPath,
        quarantineReportPath: qPath,
        repository: "metabase/metabase",
        runId: "100",
        attempt: 1,
        base: "a".repeat(40),
        tested: "b".repeat(40),
        jobId: "999",
        jobName: "MySQL 9 Enterprise Tests",
        suite: "app-db",
        version: "be-tests-mysql-9-ee",
        shard: "Enterprise Tests",
        testSuite: "be-tests-mysql-9-ee",
        rawTestOutcome: "failure",
        incomplete: false,
        configuredEnforceQuarantine: true,
      });

      expect(bundle.integrity_ok).toBe(true);
      expect(bundle.unknown_reasons).toEqual([]);
      expect(bundle.discovery.discovery_write_ms).toBe(17);
      expect(bundle.timings_ms.discovery_write_ms).toBe(17);
      expect(bundle.junit.executed_var_count).toBe(2);
      expect(bundle.junit.pass_assertions).toBe(12);
      expect(bundle.junit.failure_elements).toBe(4);
      expect(bundle.junit.error_elements).toBe(2);
      expect(bundle.junit.failing_var_testcases).toHaveLength(1);
      expect(bundle.junit.failing_var_testcases[0]).toMatchObject({
        id: "metabase.a-test/multi-problem-test",
        failure_count: 4,
        error_count: 1,
        outcome: "fail+error",
      });
      expect(bundle.junit.varless_errors).toHaveLength(1);
      expect(bundle.junit.unattributed_missing_executions).toEqual([
        "metabase.a-test/fixture-skipped-test",
      ]);
    });
  });

  it("marks truncated XML, missing configuration, nested summaries, duplicate discovered IDs, and missing discovery/summary as unknown", () => {
    expect(
      parseHawkJunitXml(
        "<testsuite><testcase classname='a' name='b' assertions='1'>",
        "bad.xml",
      ).ok,
    ).toBe(false);
    expect(
      parseDiscoveryFile(
        `${JSON.stringify({ schema: 1, discovered_count: 1 })}\nns/a\n`,
      ).error,
    ).toBe("discovery-missing-configuration");
    expect(
      parseDiscoveryFile(
        `${JSON.stringify({ schema: 1, configuration: { only: "test" }, discovered_count: 2 })}\nns/a\nns/a\n`,
      ).ok,
    ).toBe(false);

    withTempDir((dir) => {
      const junitDir = join(dir, "junit");
      mkdirSync(join(junitDir, "p0"), { recursive: true });
      writeFileSync(
        join(junitDir, "p0", "mb_hawk_summary.json"),
        JSON.stringify({ test: 0, pass: 0, fail: 0, error: 0 }),
      );
      const bundle = collectShardEvidence({
        junitDir,
        discoveryPath: join(dir, "missing.txt"),
        repository: "metabase/metabase",
        runId: "100",
        attempt: 1,
        base: "a".repeat(40),
        tested: "b".repeat(40),
        jobId: "1",
        jobName: "Java 25 Enterprise Tests",
        suite: "backend",
        version: "java-25",
        shard: "ee",
        testSuite: "be-tests-java-25-ee",
        rawTestOutcome: "failure",
        incomplete: true,
        configuredEnforceQuarantine: false,
      });
      expect(bundle.integrity_ok).toBe(false);
      expect(bundle.unknown_reasons).toEqual(
        expect.arrayContaining([
          "incomplete-test-run",
          "missing-discovery-manifest",
          "unexpected-hawk-summaries:p0/mb_hawk_summary.json",
        ]),
      );
      expect(bundle.quarantine.status).toBe("unknown");
    });
  });
});

describe("backend-test-shadow-reconcile", () => {
  const identity = {
    repository: "metabase/metabase",
    run_id: "12345",
    attempt: 1,
    base: "a".repeat(40),
    tested: "b".repeat(40),
  };

  function makeSignedPlan(affectedNamespaces: string[]) {
    const affectedEntries = affectedNamespaces
      .map((ns) => `${ns} {:path "test/${ns}.clj"}`)
      .join(" ");
    const edn = `{:identity {:schema 1 :repository "${identity.repository}" :run-id "${identity.run_id}" :attempt 1 :base "${identity.base}" :tested "${identity.tested}"} :affected {${affectedEntries}} :changes [] :reasons {}}`;
    const raw = Buffer.from(edn, "utf8");
    const digest = createHash("sha256").update(raw).digest("hex");
    const gz = gzipSync(raw);
    const meta: ShadowPlanMeta = {
      schema: 1,
      identity,
      status: "planned",
      fallback_reason: null,
      rejected_sample: null,
      plan_sha256: digest,
      affected_namespaces: [...affectedNamespaces].sort(),
      changes_count: 1,
      reasons_count: affectedNamespaces.length,
    };
    return { digest, gz, meta };
  }

  function makeValidJavaEeBundle(overrides?: {
    jobId?: string;
    jobName?: string;
    configuration?: Record<string, unknown> | null;
  }) {
    return {
      schema: 1 as const,
      identity: {
        ...identity,
        job_id: overrides?.jobId ?? "1",
        job_name: overrides?.jobName ?? "Java 25 Enterprise Tests",
        suite: "backend" as const,
        version: "java-25",
        shard: "ee",
        shard_slug: "ee",
        test_suite: "be-tests-java-25-ee",
      },
      configuration:
        overrides?.configuration !== undefined
          ? overrides.configuration
          : {
              only: "enterprise/backend/test",
              "exclude-tags": ["mb/driver-tests", "mb/old-migrations-test"],
            },
      raw_test_outcome: "failure",
      incomplete: false,
      configured_enforce_quarantine: false,
      integrity_ok: true,
      unknown_reasons: [],
      discovery: {
        ok: true,
        discovered_count: 2,
        unique_count: 2,
        discovery_write_ms: 12,
        ordered_ids: [
          "metabase.affected-test/pass-test",
          "metabase.omitted-test/fail-test",
        ],
      },
      hawk_summary: { test: 2, pass: 1, fail: 1, error: 0 },
      junit: {
        ok: true,
        xml_file_count: 2,
        executed_var_count: 2,
        pass_assertions: 1,
        failure_elements: 1,
        error_elements: 0,
        failing_var_testcases: [
          {
            id: "metabase.omitted-test/fail-test",
            classname: "metabase.omitted-test",
            name: "fail-test",
            assertions: 1,
            failure_count: 1,
            error_count: 0,
            outcome: "fail" as const,
          },
        ],
        executed_testcases: [],
        varless_errors: [],
        unattributed_missing_executions_count: 0,
        unattributed_missing_executions: [],
      },
      quarantine: {
        status: "evaluated" as const,
        verdict: {
          schema: 1,
          status: "evaluated" as const,
          suite: "be-tests-java-25-ee",
          configured_enforce: false,
          dry_run: true,
          should_fail: true,
          enforced: false,
          inconclusive: false,
          reason: "1 of 1 failure(s) are NOT quarantined",
          suite_exempt_glob: null,
          quarantined: [],
          unquarantined: [
            {
              file_path: "",
              test_path: "metabase.omitted-test",
              test_name: "fail-test",
            },
          ],
        },
      },
      timings_ms: { discovery_write_ms: 12, bun_setup_ms: 100, parse_ms: 20 },
    };
  }

  it("verifies EDN digest and :affected binding against independent producer output", () => {
    expect(parseEdn('{:a [1 2 "x\\ny"] :b #{:k}}') instanceof Map).toBe(true);
    const { digest, gz, meta } = makeSignedPlan([
      "metabase.a-test",
      "metabase.b-test",
    ]);
    const ok = verifyShadowPlan({
      expectedIdentity: identity,
      producerPlanStatus: "planned",
      producerPlanDigest: digest,
      meta,
      planEdnGzBytes: gz,
    });
    expect(ok.status).toBe("planned");
    expect(ok.affected_namespaces).toEqual([
      "metabase.a-test",
      "metabase.b-test",
    ]);

    const badProducer = verifyShadowPlan({
      expectedIdentity: identity,
      producerPlanStatus: "planned",
      producerPlanDigest: "0".repeat(64),
      meta,
      planEdnGzBytes: gz,
    });
    expect(badProducer.status).toBe("unknown-invalid-plan");
    expect(badProducer.errors).toContain("producer-digest-differs-from-meta");

    const badAffected = verifyShadowPlan({
      expectedIdentity: identity,
      producerPlanStatus: "planned",
      producerPlanDigest: digest,
      meta: { ...meta, affected_namespaces: ["metabase.a-test"] },
      planEdnGzBytes: gz,
    });
    expect(badAffected.status).toBe("unknown-invalid-plan");
    expect(badAffected.errors).toContain("edn-affected-differs-from-meta");
  });

  it("rejects swapped partitions, mismatched job_id/job_name, wrong artifact names, and missing configurations", () => {
    const part2Job: WorkflowJobRecord = {
      id: 77,
      name: "app-db-tests / MySQL 9 EE App DB Tests (Part 2)",
      status: "completed",
      conclusion: "success",
    };
    const swappedPartitionBundle = {
      ...makeValidJavaEeBundle({
        jobId: "77",
        jobName: "MySQL 9 EE App DB Tests (Part 2)",
      }),
      identity: {
        ...identity,
        job_id: "77",
        job_name: "MySQL 9 EE App DB Tests (Part 2)",
        suite: "app-db" as const,
        version: "be-tests-mysql-9-ee",
        shard: "EE App DB Tests (Part 2)",
        shard_slug: "ee-app-db-tests-part-2",
        test_suite: "be-tests-mysql-9-ee",
      },
      configuration: {
        only: "test",
        "partition/total": 3,
        "partition/index": 1, // Swapped! Part 2 expects index 0
        "exclude-tags": [
          "mb/driver-tests",
          "mb/transforms-python-test",
          "mb/old-migrations-test",
          "mb/app-db-migrations-test",
        ],
      },
    };
    expect(
      validateShardContract({
        identity,
        job: part2Job,
        artifactName:
          "backend-shadow-shard-12345-attempt-1-app-db-be-tests-mysql-9-ee-ee-app-db-tests-part-2",
        bundle: swappedPartitionBundle,
      }),
    ).toContain("shard-config-partition-index-mismatch:1!=0");

    // Matching job_id with wrong job_name is rejected
    expect(
      validateShardContract({
        identity,
        job: {
          id: 1,
          name: "backend-tests / Java 25 Enterprise Tests",
          status: "completed",
          conclusion: "failure",
        },
        artifactName: "backend-shadow-shard-12345-attempt-1-backend-java-25-ee",
        bundle: makeValidJavaEeBundle({
          jobId: "1",
          jobName: "Java 25 OSS App DB Tests (Part 1)",
        }),
      }),
    ).toContain(
      "shard-job-name-mismatch:backend-tests / Java 25 OSS App DB Tests (Part 1)!=backend-tests / Java 25 Enterprise Tests",
    );

    // Missing configuration is rejected
    expect(
      validateShardContract({
        identity,
        job: {
          id: 1,
          name: "backend-tests / Java 25 Enterprise Tests",
          status: "completed",
          conclusion: "failure",
        },
        artifactName: "backend-shadow-shard-12345-attempt-1-backend-java-25-ee",
        bundle: makeValidJavaEeBundle({ configuration: null }),
      }),
    ).toContain("shard-missing-configuration");
  });

  it("classifies app-DB snapshot-drift legs as out-of-scope while keeping Java Part 1 in-scope", () => {
    expect(
      isAppDbSnapshotDriftJob(
        "app-db-tests / Postgres Latest EE App DB Tests (Part 1)",
        true,
      ),
    ).toBe(true);
    expect(
      isAppDbSnapshotDriftJob(
        "app-db-tests / MariaDB 10.6 EE App DB Tests (Part 1)",
        true,
      ),
    ).toBe(true);
    expect(
      isAppDbSnapshotDriftJob(
        "backend-tests / Java 25 EE App DB Tests (Part 1)",
        true,
      ),
    ).toBe(false);
    expect(
      isAppDbSnapshotDriftJob(
        "app-db-tests / Postgres Latest EE App DB Tests (Part 2)",
        true,
      ),
    ).toBe(false);
    expect(
      isAppDbSnapshotDriftJob(
        "app-db-tests / Postgres Latest EE App DB Tests (Part 1)",
        false,
      ),
    ).toBe(false);
    expect(parseSuiteJobName("backend-tests / be-tests-result").kind).toBe(
      "backend-result",
    );
    expect(parseSuiteJobName("backend-tests / Cljfmt").kind).toBe(
      "backend-non-shard",
    );
  });

  it("reconciles #88291 non-shard failure, predicted omissions, quarantine exemptions, and missing shards", () => {
    const { digest, gz, meta } = makeSignedPlan(["metabase.affected-test"]);
    const plan = verifyShadowPlan({
      expectedIdentity: identity,
      producerPlanStatus: "planned",
      producerPlanDigest: digest,
      meta,
      planEdnGzBytes: gz,
    });
    const jobs: WorkflowJobRecord[] = [
      {
        id: 1,
        name: "backend-tests / Java 25 Enterprise Tests",
        status: "completed",
        conclusion: "failure",
      },
      {
        id: 2,
        name: "backend-tests / Java 25 EE App DB Tests (Part 1)",
        status: "completed",
        conclusion: "success",
      },
      {
        id: 3,
        name: "backend-tests / Cljfmt",
        status: "completed",
        conclusion: "failure",
      },
      {
        id: 4,
        name: "backend-tests / be-tests-result",
        status: "completed",
        conclusion: "failure",
      },
      {
        id: 5,
        name: "app-db-tests / MariaDB 10.6 EE App DB Tests (Part 1)",
        status: "completed",
        conclusion: "success",
      },
      {
        id: 6,
        name: "app-db-tests / app-db-tests-result",
        status: "completed",
        conclusion: "success",
      },
    ];
    const report = reconcileRun({
      identity,
      plan,
      jobs,
      shardBundles: [
        {
          artifactName:
            "backend-shadow-shard-12345-attempt-1-backend-java-25-ee",
          bundle: makeValidJavaEeBundle(),
        },
      ],
      backendTestsResult: "failure",
      appDbTestsResult: "success",
      appDbSnapshotDrift: true,
    });

    expect(report.summary.expected_in_scope_shards).toBe(2);
    expect(report.summary.out_of_scope_shards).toBe(1);
    expect(report.summary.predicted_omission_shards).toBe(1);
    expect(report.summary.unknown_shards).toBe(1);
    expect(report.summary.total_predicted_omissions).toBe(1);
    expect(
      report.shards[0].quarantine.unquarantined_predicted_omissions,
    ).toEqual(["metabase.omitted-test/fail-test"]);
    expect(report.summary.total_unquarantined_predicted_omissions).toBeNull();
    expect(report.suite_results.be_tests_result_job_conclusion).toBe("failure");
    expect(report.suite_results.non_shard_backend_jobs).toEqual([
      { name: "backend-tests / Cljfmt", conclusion: "failure" },
    ]);
  });

  it("splits inventory date windows, preserves attempt-1 conclusion over cancelled attempt-2, and classifies every denominator state", () => {
    const windows = splitDateWindows(
      "2026-12-01T00:00:00Z",
      "2026-12-02T00:00:00Z",
      6,
    );
    expect(windows).toHaveLength(4);
    expect(windows[0].startIso).toBe("2026-12-01T00:00:00.000Z");
    expect(windows[3].endIso).toBe("2026-12-02T00:00:00.000Z");

    const basePlanJob: WorkflowJobRecord[] = [
      {
        id: 10,
        name: "backend-shadow-plan",
        status: "completed",
        conclusion: "success",
        created_at: "2026-12-01T00:00:00Z",
        started_at: "2026-12-01T00:00:30Z",
        completed_at: "2026-12-01T00:01:30Z",
      },
      {
        id: 11,
        name: "backend-tests / be-tests-result",
        status: "completed",
        conclusion: "failure",
      },
    ];

    // Historical #46036006747 shape: attempt 1 failed with valid planned evidence, attempt 2 was cancelled.
    const plannedDespiteAttempt2Cancel = buildInventoryAttemptRecord({
      repository: "metabase/metabase",
      runId: 46036006747,
      headSha: "b".repeat(40),
      attempt1Status: "completed",
      attempt1Conclusion: "failure",
      latestConclusion: "cancelled",
      prNumber: 88111,
      prState: "closed",
      prMerged: true,
      createdAt: "2026-12-01T00:00:00Z",
      updatedAt: "2026-12-01T00:30:00Z",
      jobs: basePlanJob,
      hasPlanArtifact: true,
      hasReconcileArtifact: true,
      planMeta: {
        schema: 1,
        identity: {
          repository: "metabase/metabase",
          run_id: "46036006747",
          attempt: 1,
          base: "a".repeat(40),
          tested: "b".repeat(40),
        },
        status: "planned",
        fallback_reason: null,
        rejected_sample: null,
        plan_sha256: "f".repeat(64),
        affected_namespaces: ["metabase.a-test"],
        changes_count: 1,
        reasons_count: 1,
      },
      reconcileSummary: {
        schema: 1,
        identity: {
          repository: "metabase/metabase",
          run_id: "46036006747",
          attempt: 1,
        },
        plan_status: "planned",
        summary: {
          unknown_shards: 0,
          total_predicted_omissions: 0,
          total_unquarantined_predicted_omissions: 0,
        },
      },
    });
    expect(plannedDespiteAttempt2Cancel.denominator_state).toBe("planned");
    expect(plannedDespiteAttempt2Cancel.attempt1_conclusion).toBe("failure");
    expect(plannedDespiteAttempt2Cancel.latest_conclusion).toBe("cancelled");
    expect(plannedDespiteAttempt2Cancel.pr_merged).toBe(true);

    // Every remaining denominator state is reachable through real planMeta / reconcileSummary inputs.
    for (const [status, expected] of [
      ["fallback", "fallback"],
      ["fast-rejected", "fast-rejected"],
      ["transfer-error", "transfer-error"],
      ["timeout", "timeout"],
    ] as const) {
      const rec = buildInventoryAttemptRecord({
        repository: "metabase/metabase",
        runId: 1001,
        headSha: "b".repeat(40),
        attempt1Status: "completed",
        attempt1Conclusion: "success",
        latestConclusion: "success",
        prNumber: null,
        prState: null,
        prMerged: null,
        createdAt: null,
        updatedAt: null,
        jobs: basePlanJob,
        hasPlanArtifact: true,
        hasReconcileArtifact: false,
        planMeta: {
          schema: 1,
          identity: {
            repository: "metabase/metabase",
            run_id: "1001",
            attempt: 1,
            base: "a".repeat(40),
            tested: "b".repeat(40),
          },
          status,
          fallback_reason: status,
          rejected_sample: null,
          plan_sha256: null,
          affected_namespaces: [],
          changes_count: 0,
          reasons_count: 0,
        },
        reconcileSummary: null,
      });
      expect(rec.denominator_state).toBe(expected);
    }

    // Planned run missing reconcile artifact -> unknown (never silently planned!)
    expect(
      classifyAttemptDenominator({
        attempt1Conclusion: "success",
        shadowPlanJobConclusion: "success",
        planMetaStatus: "planned",
        hasPlanArtifact: true,
        hasValidReconcileArtifact: false,
        reconcileUnknownShards: 0,
      }),
    ).toBe("unknown");

    expect(
      classifyAttemptDenominator({
        attempt1Conclusion: "cancelled",
        shadowPlanJobConclusion: "cancelled",
        planMetaStatus: null,
        hasPlanArtifact: false,
        hasValidReconcileArtifact: false,
        reconcileUnknownShards: 0,
      }),
    ).toBe("cancelled");
    expect(
      classifyAttemptDenominator({
        attempt1Conclusion: "success",
        shadowPlanJobConclusion: null,
        planMetaStatus: null,
        hasPlanArtifact: false,
        hasValidReconcileArtifact: false,
        reconcileUnknownShards: 0,
      }),
    ).toBe("gate-excluded");
    expect(
      classifyAttemptDenominator({
        attempt1Conclusion: "success",
        shadowPlanJobConclusion: "success",
        planMetaStatus: null,
        hasPlanArtifact: false,
        hasValidReconcileArtifact: false,
        reconcileUnknownShards: 0,
      }),
    ).toBe("missing-artifact");

    const telemetry = computeRunnerTelemetry([
      ...basePlanJob,
      {
        id: 2,
        name: "backend-tests / Java 25 Enterprise Tests",
        status: "completed",
        conclusion: "success",
        created_at: "2026-12-01T00:00:00Z",
        started_at: "2026-12-01T00:02:00Z",
        completed_at: "2026-12-01T00:12:00Z",
      },
    ]);
    expect(telemetry.shadow_runner_minutes).toBe(1);
    expect(telemetry.total_runner_minutes).toBe(11);
    expect(telemetry.max_queue_delay_seconds).toBe(120);

    // Empty run.pull_requests recovers closed unmerged regressions (#88337 exact head SHA, #87715 commit membership) and rejects ambiguity
    expect(extractRunPrNumber([])).toBeNull();
    expect(extractRunPrNumber([{ number: 90098 }])).toBe(90098);
    expect(
      selectUniquePrForHeadSha(
        [
          {
            number: 88337,
            state: "closed",
            merged_at: null,
            head: { sha: "9f0850127a" },
          },
        ],
        "9f0850127a",
      ),
    ).toEqual({ number: 88337, state: "closed", merged: false });
    expect(
      selectUniquePrForHeadSha(
        [
          {
            number: 87715,
            state: "closed",
            merged_at: null,
            head: { sha: "newer-head-sha" },
          },
        ],
        "earlier-commit-sha",
        new Set([87715]),
      ),
    ).toEqual({ number: 87715, state: "closed", merged: false });
    expect(
      selectUniquePrForHeadSha(
        [
          { number: 1, state: "closed", merged_at: null, head: { sha: "x" } },
          { number: 2, state: "closed", merged_at: null, head: { sha: "x" } },
        ],
        "x",
      ),
    ).toBeNull();
    expect(
      selectUniquePrForHeadSha(
        [
          {
            number: 1,
            state: "closed",
            merged_at: null,
            head: { sha: "other" },
          },
        ],
        "unmatched",
      ),
    ).toBeNull();

    // Rate-limit header delay computation
    expect(
      computeRateLimitDelayMs(new Headers({ "retry-after": "30" }), 1_000_000),
    ).toBe(31_000);
    expect(
      computeRateLimitDelayMs(
        new Headers({
          "x-ratelimit-remaining": "0",
          "x-ratelimit-reset": "1060",
        }),
        1_000_000,
      ),
    ).toBe(61_000);

    // Checkpoint JSONL persistence, immutability eligibility, and mutable conclusion refresh
    expect(canReuseImmutableAttempt1(plannedDespiteAttempt2Cancel)).toBe(true);
    expect(
      canReuseImmutableAttempt1({
        ...plannedDespiteAttempt2Cancel,
        denominator_state: "missing-artifact",
      }),
    ).toBe(false);
    const refreshed = refreshMutableInventoryFields(
      {
        ...plannedDespiteAttempt2Cancel,
        latest_conclusion: "failure",
        pr_state: "open",
        pr_merged: false,
      },
      {
        latestConclusion: "cancelled",
        updatedAt: "2026-12-04T00:00:00Z",
        prNumber: 88111,
        prState: "closed",
        prMerged: true,
      },
    );
    expect(refreshed.attempt1_conclusion).toBe("failure");
    expect(refreshed.latest_conclusion).toBe("cancelled");
    expect(refreshed.pr_state).toBe("closed");
    expect(refreshed.pr_merged).toBe(true);

    withTempDir((dir) => {
      const cp = join(dir, "inventory.checkpoint.jsonl");
      appendCheckpointRecord(cp, plannedDespiteAttempt2Cancel);
      const loaded = loadCheckpointRecords(cp);
      expect(loaded.size).toBe(1);
      expect(loaded.get(46036006747)?.denominator_state).toBe("planned");
    });
  });
});
