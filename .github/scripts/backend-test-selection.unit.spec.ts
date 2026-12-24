import { spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { join } from "node:path";

import { load } from "js-yaml";

type Step = {
  id?: string;
  name?: string;
  if?: string;
  run?: string;
  env?: Record<string, string>;
  with?: Record<string, string>;
};
type Job = {
  if?: string;
  uses?: string;
  with?: Record<string, string>;
  steps?: Step[];
  outputs?: Record<string, string>;
  needs?: string[];
};
type Workflow = {
  on?: { pull_request?: { types: string[] } };
  jobs: Record<string, Job>;
};

function workflow(name: string) {
  // These fixtures load the repository's own workflow definitions.
  return load(
    readFileSync(join(__dirname, "../workflows", `${name}.yml`), "utf8"),
  ) as Workflow;
}

function evaluate<T>(expression: string, scope: Record<string, unknown>): T {
  const source = expression.trim().replace(/^\$\{\{|\}\}$/g, "");
  // Only expressions from the checked-in workflows are evaluated.
  return new Function(...Object.keys(scope), `return (${source})`)(
    ...Object.values(scope),
  ) as T;
}

const gate = workflow("test.gate");
const runTests = workflow("run-tests");
const backend = workflow("backend");
const appDb = workflow("app-db");
const staticViz = workflow("static-viz");
// This fixture reads the checked-in composite action's declared steps.
const driverAction = load(
  readFileSync(join(__dirname, "../actions/test-driver/action.yml"), "utf8"),
) as { runs: { steps: Step[] } };

function required<T>(value: T | undefined): T {
  if (value === undefined) {
    throw new Error("Missing workflow fixture input");
  }
  return value;
}

function targetDirectory(run: (directory: string) => void) {
  mkdirSync("target", { recursive: true });
  const directory = mkdtempSync(
    join(process.cwd(), "target", "backend-selection-test-"),
  );
  try {
    run(directory);
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

function verdict({
  labels = [],
  ref = "pr/merge",
  base = "master",
  stack = null,
}: {
  labels?: string[];
  ref?: string;
  base?: string;
  stack?: { base: { ref: string }; position: number; size: number } | null;
} = {}) {
  const expression = gate.jobs["should-run"].steps?.find(
    (step) => step.id === "decide",
  )?.env?.VERDICT;
  if (!expression) {
    throw new Error("Missing gate verdict expression");
  }
  return evaluate<string>(expression.replaceAll("labels.*.name", "labels"), {
    github: {
      ref_name: ref,
      event: { pull_request: { labels, base: { ref: base }, stack } },
    },
    contains: (values: string[], value: string) => values.includes(value),
    startsWith: (value: string, prefix: string) => value.startsWith(prefix),
  });
}

function appDbMatrix(forceRun: boolean, filters: string[]) {
  const script = appDb.jobs["app-db-matrix"].steps?.find(
    (step) => step.id === "versions",
  )?.with?.script;
  if (!script) {
    throw new Error("Missing app DB matrix script");
  }
  const output: Record<string, unknown> = {};
  new Function("process", "core", script)(
    {
      env: {
        RUN_ALL: String(forceRun),
        MATCHED_FILTERS: JSON.stringify(filters),
      },
    },
    {
      info: () => {},
      setOutput: (key: string, value: string) => {
        output[key] = JSON.parse(value);
      },
    },
  );
  return output;
}

describe("original backend suite controls", () => {
  it("does not trigger when a label changes", () => {
    expect(runTests.on?.pull_request?.types).toEqual([
      "opened",
      "synchronize",
      "reopened",
    ]);
  });

  it.each([
    { labels: [] },
    { labels: ["ci:backend-test-selection"] },
    { labels: ["ci:backend-test-selection", "ci:app-db-weighted"] },
  ])("preserves the original suite gates for labels $labels", ({ labels }) => {
    expect(verdict({ labels })).toBe("defer");
    expect(backend.jobs.gate.with?.filters?.split(" ")).toContain(
      "backend_all",
    );
    expect(appDb.jobs.gate.with?.filters?.split(" ")).toContain("backend_all");
  });

  it("keeps force-run ahead of skip and recognizes stack positions", () => {
    expect(verdict({ labels: ["ci:skip", "ci:run-all"] })).toBe("force-run");
    expect(verdict({ labels: ["ci:skip"] })).toBe("force-skip");
    expect(verdict({ ref: "master" })).toBe("force-run");
    const stack = { base: { ref: "master" }, position: 2, size: 3 };
    expect(verdict({ base: "branch", stack })).toBe("stack-skip");
    expect(verdict({ base: "branch", stack: { ...stack, position: 3 } })).toBe(
      "defer",
    );
    expect(verdict({ stack: { ...stack, position: 1 } })).toBe("defer");
  });

  it.each(["backend-tests", "app-db-tests"])(
    "enters %s to report stack skips but does not enter on force-skip",
    (suite) => {
      const condition = runTests.jobs[suite].if;
      if (!condition) {
        throw new Error(`Missing suite condition: ${suite}`);
      }
      const callsSuite = (verdict: string) =>
        evaluate<boolean>(
          condition.replaceAll("needs.static-viz", 'needs["static-viz"]'),
          {
            cancelled: () => false,
            needs: {
              gate: { result: "success", outputs: { verdict } },
              "static-viz": { result: "skipped" },
            },
          },
        );
      expect(callsSuite("stack-skip")).toBe(true);
      expect(callsSuite("force-skip")).toBe(false);
    },
  );

  it("keeps the extra MariaDB 10.6 migrations job for snapshot changes", () => {
    expect(appDbMatrix(false, ["backend_all"])["mariadb-extra"]).toEqual([]);
    const snapshot = appDbMatrix(false, ["backend_all", "app_db_snapshot"]);
    expect(snapshot["mariadb-extra"]).toEqual([
      expect.objectContaining({
        version: expect.objectContaining({ name: "MariaDB 10.6" }),
        job: expect.objectContaining({
          "snapshot-drift": "true",
          "test-args": expect.stringContaining(
            ":only-tags '[:mb/app-db-migrations-test]'",
          ),
        }),
      }),
    ]);
    const full = appDbMatrix(true, ["app_db_snapshot"]);
    expect(full["mariadb-extra"]).toEqual([]);
    expect(full.mariadb).toHaveLength(2);
    expect(full.mysql).toHaveLength(2);
    expect(full.postgres).toHaveLength(2);
    expect(full.shards).toHaveLength(5);
  });
});

describe("backend selection transfer", () => {
  const label = "ci:backend-test-selection";
  const prepare = required(
    runTests.jobs["static-viz"].with?.["backend-selection-base"],
  );

  function selectionBase({
    enable = false,
    labels = [label],
    eventName = "pull_request",
    attempt = "1",
    base = "master",
    stack = null,
    diffBase = "",
    tests = "",
  }: {
    enable?: boolean;
    labels?: string[];
    eventName?: string;
    attempt?: string;
    base?: string;
    stack?: { base: { ref: string }; position: number; size: number } | null;
    diffBase?: string;
    tests?: string;
  } = {}) {
    return evaluate<string>(
      (enable ? prepare.replace("false &&", "true &&") : prepare)
        .replaceAll("labels.*.name", "labels")
        .replaceAll("outputs.diff-base", 'outputs["diff-base"]'),
      {
        github: {
          event_name: eventName,
          run_attempt: attempt,
          event: {
            inputs: { tests },
            pull_request: {
              labels,
              base: { ref: base, sha: "event-sha" },
              stack,
            },
          },
        },
        needs: {
          gate: {
            outputs: {
              verdict: verdict({ labels, base, stack }),
              "diff-base": diffBase,
            },
          },
        },
        contains: (values: string[], value: string) => values.includes(value),
      },
    );
  }

  it("leaves all suites on their original execution with the switch off", () => {
    expect(selectionBase()).toBe("");
    for (const suite of ["backend-tests", "app-db-tests"]) {
      expect(runTests.jobs[suite].with?.["backend-selection-base"]).toBe(
        prepare,
      );
    }
    const consumers = Object.entries(runTests.jobs)
      .filter(([, config]) =>
        Object.keys(config.with ?? {}).some((key) =>
          key.startsWith("backend-selection"),
        ),
      )
      .map(([name]) => name);
    expect(consumers).toEqual(["static-viz", "backend-tests", "app-db-tests"]);
  });

  it("requires an ordinary opted-in first attempt and the exact applicable base", () => {
    expect(selectionBase({ enable: true })).toBe("event-sha");
    for (const overrides of [
      { labels: [] },
      { labels: [label, "ci:app-db-weighted"] },
      { labels: [label, "ci:run-all"] },
      { labels: [label, "ci:skip"] },
      { attempt: "2" },
      { tests: "metabase.example/test" },
      { eventName: "workflow_dispatch" },
      { base: "release" },
    ]) {
      expect(selectionBase({ enable: true, ...overrides })).toBe("");
    }
    const stack = { base: { ref: "master" }, size: 3, position: 3 };
    expect(
      selectionBase({
        enable: true,
        stack,
        base: "parent",
        diffBase: "stack-sha",
      }),
    ).toBe("stack-sha");
    expect(selectionBase({ enable: true, stack, base: "parent" })).toBe("");
    expect(
      selectionBase({
        enable: true,
        stack: { ...stack, position: 2 },
        base: "parent",
        diffBase: "stack-sha",
      }),
    ).toBe("");
    expect(
      selectionBase({ enable: true, stack: { ...stack, position: 1 } }),
    ).toBe("event-sha");
  });

  it("keeps only successful EE artifact outputs in either matrix finish order", () => {
    const job = staticViz.jobs.build;
    const start = required(
      job.steps?.find((step) => step.id === "selection-start")?.if,
    );
    function outputs(edition: string, outcome: string) {
      const runs = evaluate<boolean>(
        start.replaceAll(
          "inputs.backend-selection-base",
          'inputs["backend-selection-base"]',
        ),
        {
          matrix: { edition },
          inputs: { "backend-selection-base": "event-sha" },
          github: { run_attempt: "1" },
        },
      );
      const result = Object.entries(required(job.outputs)).map<
        [string, string]
      >(([key, expression]) => [
        key,
        evaluate<string>(
          expression
            .replaceAll("steps.upload-selection", 'steps["upload-selection"]')
            .replaceAll("outputs.artifact-id", 'outputs["artifact-id"]'),
          {
            steps: {
              "upload-selection": {
                outcome: runs ? outcome : "skipped",
                outputs: { "artifact-id": "123" },
              },
              selection: { outputs: { digest: "digest" } },
            },
          },
        ),
      ]);
      // The runner omits empty job outputs when it merges matrix results.
      return Object.fromEntries(result.filter(([, value]) => value !== ""));
    }
    const ee = outputs("ee", "success");
    const oss = outputs("oss", "success");
    const expected = {
      "backend-selection-id": "123",
      "backend-selection-digest": "digest",
    };
    expect({ ...ee, ...oss }).toEqual(expected);
    expect({ ...oss, ...ee }).toEqual(expected);
    expect(outputs("ee", "failure")).toEqual({});
  });

  it.each([backend.jobs["be-tests"], appDb.jobs["be-tests-mariadb"]])(
    "does not start a download without successful preparation",
    (job) => {
      const download = required(
        job.steps?.find((step) => step.id === "download-selection"),
      );
      const condition = required(download.if).replaceAll(
        "steps.prepare-selection",
        'steps["prepare-selection"]',
      );
      const downloadRuns = (outcome: string, directory: string) =>
        evaluate<boolean>(condition, {
          steps: { "prepare-selection": { outcome, outputs: { directory } } },
        });
      expect(downloadRuns("success", "")).toBe(false);
      expect(downloadRuns("failure", "partial")).toBe(false);
      expect(downloadRuns("skipped", "")).toBe(false);
      expect(downloadRuns("success", "fresh")).toBe(true);
      expect(download.with?.["artifact-ids"]).toBe(
        "${{ inputs.backend-selection-id }}",
      );
    },
  );

  it("prepares a fresh directory only for valid transfer metadata and skips an expired producer", () => {
    targetDirectory((directory) => {
      const output = join(directory, "output");
      const script = join(__dirname, "backend-test-selection.sh");
      const env = {
        ...process.env,
        RUNNER_TEMP: directory,
        GITHUB_OUTPUT: output,
      };
      const invalid = spawnSync("bash", [script, "prepare"], {
        env: {
          ...env,
          BACKEND_SELECTION_ID: "123",
          BACKEND_SELECTION_DIGEST: "invalid",
        },
        encoding: "utf8",
      });
      expect(invalid.stdout).toContain(
        "fallback: missing or invalid artifact metadata",
      );
      const expired = spawnSync("bash", [script, "produce"], {
        env: { ...env, BACKEND_SELECTION_STARTED: "1" },
        encoding: "utf8",
      });
      expect(expired.stdout).toContain("fallback: insufficient build time");
      const valid = spawnSync("bash", [script, "prepare"], {
        env: {
          ...env,
          BACKEND_SELECTION_ID: "123",
          BACKEND_SELECTION_DIGEST: "0".repeat(64),
        },
        encoding: "utf8",
      });
      expect(valid.status).toBe(0);
      expect(readFileSync(output, "utf8")).toMatch(
        /^directory=.+\/backend-selection\.[A-Za-z0-9]+\n$/,
      );
    });
  });

  it("accepts only a completed shard whose summary agrees with its fresh decision", () => {
    targetDirectory((directory) => {
      const script = join(__dirname, "backend-test-selection.sh");
      const env = { ...process.env, BACKEND_SELECTION_DIR: directory };
      const run = () =>
        spawnSync("bash", [script, "check"], {
          cwd: directory,
          env,
          encoding: "utf8",
        });
      const decision = join(directory, "decision.json");
      const summary = join(directory, "target/junit/mb_hawk_summary.json");
      expect(run().status).toBe(1);
      mkdirSync(join(directory, "target/junit"), { recursive: true });
      writeFileSync(
        decision,
        JSON.stringify({ original: 4, selected: 0, reason: "verified-empty" }),
      );
      writeFileSync(
        summary,
        JSON.stringify({ test: 0, pass: 0, fail: 0, error: 0 }),
      );
      expect(run().status).toBe(0);
      writeFileSync(
        summary,
        JSON.stringify({ test: 1, pass: 1, fail: 0, error: 0 }),
      );
      expect(run().status).toBe(1);
      writeFileSync(
        decision,
        JSON.stringify({
          original: 4,
          selected: 1,
          reason: "affected-namespaces",
        }),
      );
      expect(run().status).toBe(0);
      rmSync(summary);
      expect(run().status).toBe(1);
    });
  });

  it.each([
    { original: 12, selected: 4, reason: "affected-namespaces", executed: 3 },
    { original: 7067, selected: 7067, reason: "fallback", executed: 7066 },
    { original: 12, selected: 1, reason: "affected-namespaces", executed: 0 },
  ])(
    "accepts fixture skips in a completed $reason shard ($executed of $selected)",
    ({ original, selected, reason, executed }) => {
      targetDirectory((directory) => {
        const script = join(__dirname, "backend-test-selection.sh");
        const junit = join(directory, "target/junit");
        const decision = join(directory, "decision.json");
        const summary = join(junit, "mb_hawk_summary.json");
        const run = () =>
          spawnSync("bash", [script, "check"], {
            cwd: directory,
            env: { ...process.env, BACKEND_SELECTION_DIR: directory },
            encoding: "utf8",
          }).status;
        mkdirSync(junit, { recursive: true });
        writeFileSync(decision, JSON.stringify({ original, selected, reason }));
        const completed = {
          test: executed,
          pass: executed * 2,
          fail: 0,
          error: 0,
        };
        writeFileSync(summary, JSON.stringify(completed));
        expect(run()).toBe(0);
        for (const counts of [
          { test: selected + 1 },
          { test: -1 },
          { test: 0.5 },
          { pass: -1 },
          { pass: 0.5 },
          { fail: 1 },
          { error: 1 },
        ]) {
          writeFileSync(summary, JSON.stringify({ ...completed, ...counts }));
          expect(run()).toBe(1);
        }
        writeFileSync(summary, JSON.stringify(completed));
        for (const invalidDecision of [
          { original: String(original), selected, reason },
          { original, selected: selected - 0.5, reason },
          { original, selected, reason: "verified-empty" },
          { original, selected: 0, reason },
        ]) {
          writeFileSync(decision, JSON.stringify(invalidDecision));
          expect(run()).toBe(1);
        }
        rmSync(decision);
        expect(run()).toBe(1);
      });
    },
  );
});

describe("backend test arguments and verdicts", () => {
  it("looks only for retry artifacts from the immediately preceding attempt", () => {
    targetDirectory((directory) => {
      const output = join(directory, "env");
      const env = {
        ...process.env,
        GITHUB_RUN_ATTEMPT: "3",
        GITHUB_ENV: output,
      };
      const java = required(backend.jobs["be-tests"].steps);
      const driver = driverAction.runs.steps;
      const run = (steps: Step[], name: string, extraEnv = {}) => {
        const shell = required(steps.find((step) => step.name === name)?.run);
        expect(
          spawnSync("bash", ["-e", "-c", shell], {
            env: { ...env, ...extraEnv },
          }).status,
        ).toBe(0);
      };
      run(java, "Resolve previous attempt");
      run(driver, "Resolve rerun artifact names", {
        RERUN_ARTIFACT_BASE: "failed-tests-be-tests-postgres-latest-ee-(2)",
      });
      expect(readFileSync(output, "utf8").trim().split("\n")).toEqual([
        "RERUN_PREV_ATTEMPT=2",
        "RERUN_ARTIFACT=failed-tests-be-tests-postgres-latest-ee-(2)-attempt-3",
        "RERUN_PREV_ARTIFACT=failed-tests-be-tests-postgres-latest-ee-(2)-attempt-2",
      ]);
      expect(
        java.find((step) => step.name === "Restore previously-failed tests")
          ?.with?.pattern,
      ).toContain("${{ env.RERUN_PREV_ATTEMPT }}");
      expect(
        driver.find(
          (step) => step.name === "Restore the previous attempt's test lists",
        )?.with?.pattern,
      ).toBe("${{ env.RERUN_PREV_ARTIFACT }}");
    });
  });

  it.each(["java", "app-db"])(
    "preserves explicit requests and retry evidence in %s",
    (suite) => {
      targetDirectory((directory) => {
        const driver = suite === "app-db";
        const original = ":only '\"test\"'";
        const step = driver
          ? driverAction.runs.steps.find((step) => step.id === "run-test")
          : backend.jobs["be-tests"].steps?.find(
              (step) => step.id === "run-java-tests",
            );
        const artifactArgs = required(
          appDb.jobs["be-tests-mariadb"].steps?.find(
            (step) => step.id === "test-driver",
          )?.with?.["test-args"],
        );
        mkdirSync(join(directory, "target"));
        const failedFile = join(directory, "target/failed-tests");
        function args(
          attempt: string,
          explicit = "",
          downloaded = false,
          deadline = false,
        ) {
          const driverArgs = evaluate<string>(
            artifactArgs
              .replaceAll("matrix.job.test-args", 'matrix.job["test-args"]')
              .replaceAll(
                "steps.download-selection",
                'steps["download-selection"]',
              ),
            {
              format: (_pattern: string, a: string, b: string) => a + b,
              matrix: { job: { "test-args": original } },
              steps: {
                "download-selection": {
                  outcome: downloaded ? "success" : "skipped",
                },
              },
            },
          );
          const values: Record<string, string> = {
            "github.run_attempt": attempt,
            "matrix.job.edition": "ee",
            "inputs.edition": "ee",
            "matrix.job.test-args": original,
            "inputs.test-args": driverArgs,
            "inputs.granular-rerun": "true",
            "env.__ADDITIONAL_EXCLUDED_TAG__": ":mb/old-migrations-test",
          };
          const script = required(step?.run).replace(
            /\$\{\{\s*(.*?)\s*\}\}/g,
            (_, key: string) => required(values[key]),
          );
          const result = spawnSync(
            "bash",
            [
              "-e",
              "-c",
              `clojure() { printf 'arg=%s\\n' "$@"; }\ntimeout() { shift 3; "$@"; }\n${script}`,
            ],
            {
              cwd: directory,
              env: {
                ...process.env,
                ONLY_TESTS: explicit,
                PROFILE_TESTS: "false",
                SELECTION_DOWNLOADED: String(downloaded),
                TEST_DEADLINE_EPOCH: deadline
                  ? String(Math.floor(Date.now() / 1000) + 120)
                  : "",
              },
              encoding: "utf8",
            },
          );
          expect(result.stderr).toBe("");
          expect(result.status).toBe(0);
          return result.stdout
            .split("\n")
            .filter((line) => line.startsWith("arg="))
            .slice(1)
            .map((line) => line.slice(4));
        }
        expect(args("1", "", true)).toEqual(
          expect.arrayContaining([
            ":only",
            '"test"',
            ":backend-test-selection",
            "true",
          ]),
        );
        expect(args("1")).not.toContain(":backend-test-selection");
        writeFileSync(failedFile, "[metabase.example/failed]");
        expect(args("3")).toEqual([":only", "[metabase.example/failed]"]);
        expect(args("3", "metabase.example/explicit")).toEqual([
          ":only",
          "[metabase.example/explicit]",
        ]);
        expect(args("1", "metabase.example/explicit", true)).toEqual([
          ":only",
          "[metabase.example/explicit]",
        ]);
        rmSync(failedFile);
        expect(args("3").slice(-2)).toEqual([":only", '"test"']);
        writeFileSync(
          join(directory, "target/passed-tests"),
          "metabase.example/passed\n",
        );
        const recovery = driver
          ? args("3", "", false, true)
          : args("3", "", true);
        expect(recovery).not.toContain(":backend-test-selection");
        expect(recovery.slice(-2)).toEqual(
          driver
            ? [":skip-tests-file", '"target/passed-tests"']
            : [":only", '"test"'],
        );
      });
    },
  );

  it.each([
    ["be-tests-result", backend, "be-tests", "be-tests-java-25-ee"],
    [
      "app-db-tests-result",
      appDb,
      "be-tests-postgres",
      "be-tests-postgres-latest-ee",
    ],
  ] as const)(
    "%s distinguishes a blocking failure from a matching quarantine",
    (resultName, workflow, jobName, suite) => {
      const job = workflow.jobs[resultName];
      const script = required(job.steps?.[0].with?.script);
      function exit(result: string, projectResult = "success") {
        const needs = Object.fromEntries(
          required(job.needs).map((name) => [
            name,
            {
              result:
                name === jobName
                  ? result
                  : name === "project-tests"
                    ? projectResult
                    : "success",
            },
          ]),
        );
        return spawnSync(process.execPath, ["-e", script], {
          env: { ...process.env, needs: JSON.stringify(needs) },
        }).status;
      }
      expect(exit("failure")).toBe(1);
      expect(exit("cancelled")).toBe(1);
      expect(exit("success")).toBe(0);
      expect(exit("skipped")).toBe(0);
      expect(exit("success", "failure")).toBe(workflow === backend ? 1 : 0);

      targetDirectory((directory) => {
        const replayOutput = process.env.BACKEND_REPLAY_FAILURE_OUTPUT;
        const junit = replayOutput
          ? join(replayOutput, "blocking", "junit")
          : directory;
        const namespace = "metabase-enterprise.sandbox.api.dashboard-test";
        const name = "chain-filter-sandboxed-field-values-test";
        if (!replayOutput) {
          writeFileSync(
            join(junit, `${namespace}.xml`),
            `<testsuite><testcase name="${name}" classname="${namespace}"><failure message="Forced failure">forced</failure></testcase></testsuite>`,
          );
        }
        const collector = join(
          __dirname,
          "../../release/ci-conductor/src/collect-failed-backend.ts",
        );
        const gate = join(
          __dirname,
          "../../release/ci-conductor/src/check-backend-quarantine.ts",
        );
        const failed = join(directory, "failed-tests");
        const env = {
          ...process.env,
          JUNIT_DIR: junit,
          FAILED_TESTS_FILE: failed,
          CI_CONDUCTOR_BASE_URL: "https://ci-conductor.invalid",
          CI_CONDUCTOR_TEST_SUITE: suite,
          QUARANTINE_DRY_RUN: "false",
        };
        expect(
          spawnSync("bun", [collector], { env, encoding: "utf8" }).status,
        ).toBe(0);
        expect(readFileSync(failed, "utf8")).toBe(`[${namespace}/${name}]`);
        for (const match of [false, true]) {
          const entries = match
            ? [
                {
                  test_suite: suite,
                  test_name: name,
                  test_path: namespace,
                  file_path: "",
                  permalink: "",
                },
              ]
            : [];
          const mock = `globalThis.fetch = async (url) => {
            if (new URL(url).searchParams.get('suite') !== ${JSON.stringify(suite)}) throw new Error('Wrong suite');
            return Response.json({tests: ${JSON.stringify(entries)}, suites: []});
          }; await import(${JSON.stringify(gate)});`;
          const run = spawnSync("bun", ["-e", mock], { env, encoding: "utf8" });
          expect(run.status).toBe(match ? 0 : 1);
          expect(exit(run.status === 0 ? "success" : "failure")).toBe(
            match ? 0 : 1,
          );
        }
      });
    },
  );

  it("keeps active narrowing, arguments, retries, and verdicts isolated when shadow capture is enabled", () => {
    const shadowCaptureExpr = required(
      runTests.jobs["backend-tests"].with?.["backend-shadow-capture"],
    );
    const shadowJobIfExpr = required(runTests.jobs["backend-shadow-plan"].if);
    function evalShadow(
      expr: string,
      overrides: {
        matched?: string[];
        labels?: string[];
        attempt?: string;
        tests?: string;
        cancelled?: boolean;
      } = {},
    ) {
      const {
        matched = ["build_uberjar"],
        labels = [],
        attempt = "1",
        tests = "",
        cancelled = false,
      } = overrides;
      return evaluate<boolean>(
        expr
          .replaceAll("labels.*.name", "labels")
          .replaceAll("outputs.diff-base", 'outputs["diff-base"]'),
        {
          cancelled: () => cancelled,
          fromJSON: (value: string): unknown => JSON.parse(value),
          contains: (values: string[], value: string) => values.includes(value),
          github: {
            event_name: "pull_request",
            run_attempt: attempt,
            event: {
              inputs: { tests },
              pull_request: {
                base: { ref: "master", sha: "event-sha" },
                labels,
                stack: null,
              },
            },
          },
          needs: {
            gate: {
              outputs: {
                verdict: verdict({ labels, base: "master", stack: null }),
                "diff-base": "",
                matched: JSON.stringify(matched),
              },
            },
          },
        },
      );
    }

    expect(evalShadow(shadowCaptureExpr)).toBe(true);
    expect(evalShadow(shadowJobIfExpr)).toBe(true);
    expect(evalShadow(shadowJobIfExpr, { cancelled: true })).toBe(false);
    expect(
      evalShadow(shadowCaptureExpr, { matched: ["build_uberjar", "e2e_all"] }),
    ).toBe(false);
    expect(
      evalShadow(shadowCaptureExpr, {
        matched: ["build_uberjar", "build_embedding_sdk_package"],
      }),
    ).toBe(false);
    expect(evalShadow(shadowCaptureExpr, { matched: [] })).toBe(false);
    expect(
      evalShadow(shadowCaptureExpr, { labels: ["ci:app-db-weighted"] }),
    ).toBe(false);
    expect(evalShadow(shadowCaptureExpr, { attempt: "2" })).toBe(false);
    expect(
      evalShadow(shadowCaptureExpr, { tests: "metabase.example/test" }),
    ).toBe(false);

    expect(
      String(runTests.jobs["static-viz"].with?.["backend-selection-base"]),
    ).toContain("false &&");
    expect(
      String(
        appDb.jobs["be-tests-mariadb"].steps?.find(
          (s) => s.id === "test-driver",
        )?.with?.["test-args"],
      ),
    ).not.toContain("shadow");
    expect(
      String(
        backend.jobs["be-tests"].steps?.find((s) => s.id === "run-java-tests")
          ?.run,
      ),
    ).not.toContain("SHADOW");

    // Loads the repo's own composite action YAML for step condition assertions.
    const collectAction = load(
      readFileSync(
        join(__dirname, "../actions/collect-backend-shadow/action.yml"),
        "utf8",
      ),
    ) as { runs: { steps: Step[] } };
    const actionSteps = collectAction.runs.steps;
    const collectIf = required(
      actionSteps.find((s) => s.id === "collect-shadow")?.if,
    );
    const uploadIf = required(
      actionSteps.find((s) => s.name === "Upload shadow shard evidence")?.if,
    );
    expect(
      evaluate<boolean>(
        collectIf.replaceAll(
          "steps.shadow-headroom",
          'steps["shadow-headroom"]',
        ),
        {
          cancelled: () => false,
          steps: { "shadow-headroom": { outputs: { proceed: "true" } } },
        },
      ),
    ).toBe(true);
    expect(
      evaluate<boolean>(
        uploadIf
          .replaceAll("steps.shadow-headroom", 'steps["shadow-headroom"]')
          .replaceAll("steps.collect-shadow", 'steps["collect-shadow"]'),
        {
          cancelled: () => false,
          steps: {
            "shadow-headroom": { outputs: { proceed: "true" } },
            "collect-shadow": {
              outputs: { bundle: "/tmp/shard-evidence.json.gz" },
            },
          },
        },
      ),
    ).toBe(true);
    expect(
      evaluate<boolean>(
        collectIf.replaceAll(
          "steps.shadow-headroom",
          'steps["shadow-headroom"]',
        ),
        {
          cancelled: () => true,
          steps: { "shadow-headroom": { outputs: { proceed: "true" } } },
        },
      ),
    ).toBe(false);
  });
});
