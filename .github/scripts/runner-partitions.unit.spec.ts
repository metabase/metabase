import { readFileSync, readdirSync } from "fs";
import { join } from "path";

import { Evaluator, Lexer, Parser, data } from "@actions/expressions";
import { load } from "js-yaml";
import { isMatch } from "micromatch";

const RELEASE_FILES = [
  "release",
  "release-tag",
  "tag-for-release",
  "pre-release",
  "release-auto",
  "cut-release-branch",
  "release-log",
  "release-milestone-manage",
  "release-status",
  "release-embedding-sdk",
  "release-ui-package",
  "embedding-sdk-tag-latest",
  "sdk-version-bump-pr",
  "ui-package-version-bump-pr",
  "set-announce-url",
  "schedule-minor",
  "schedule-patch",
  "set-milestone",
].map((name) => `${name}.yml`);

const HARD_CODED = [
  "containerize-jar.yml: arm-ubuntu-24-2core",
  "drivers.yml: ubuntu-latest-8-cores",
  "e2e-coverage-manifest.yml: ubuntu-22.04",
  "e2e-coverage-manifest.yml: ubuntu-22.04",
  "e2e-coverage-shard.yml: ubuntu-22.04",
  "release-custom-viz.yml: ubuntu-22.04",
  "release-custom-viz.yml: ubuntu-22.04",
  "release-custom-viz.yml: ubuntu-22.04",
  "release-custom-viz.yml: ubuntu-22.04",
];

type Trigger = { branches?: string[]; tags?: string[] };
type Call = {
  inputs?: { runner?: { default?: string; required?: boolean } };
  outputs?: { runner?: { value: string } };
};
type Job = {
  "runs-on"?: string;
  uses?: string;
  with?: { runner?: string };
  needs?: string | string[];
  outputs?: { runner?: string };
  steps?: { env?: { DEFAULT_RUNNER?: string } }[];
  strategy?: { matrix?: { include?: { runner: string }[] } };
};
type Workflow = {
  on:
    | string
    | string[]
    | (Record<string, Trigger | null> & { workflow_call?: Call });
  jobs: Record<string, Job>;
};

const dir = join(__dirname, "..", "workflows");
const workflows = new Map(
  readdirSync(dir)
    .filter((file) => /\.ya?ml$/.test(file))
    .map((file) => {
      // actionlint validates the workflow schema in CI.
      const workflow = load(readFileSync(join(dir, file), "utf8")) as Workflow;
      return [file, workflow] as const;
    }),
);

function workflow(file: string) {
  const result = workflows.get(file);
  if (!result) {
    throw new Error(`Missing workflow: ${file}`);
  }
  return result;
}

function call(file: string) {
  const { on } = workflow(file);
  return typeof on === "object" && !Array.isArray(on)
    ? on.workflow_call
    : undefined;
}

const labels = {
  RUNNER_KEY_PR_MASTER: "pr-master",
  RUNNER_KEY_PR_RELEASE: "pr-release",
  RUNNER_KEY_PUSH_MASTER: "push-master",
  RUNNER_KEY_PUSH_RELEASE: "push-release",
  RUNNER_KEY_RELEASE: "release",
  DEFAULT_RUNNER_KEY: "default",
  SLIM_RUNNER_KEY: "slim",
};

const event = (event_name: string, ref: string, base_ref = "") => ({
  event_name,
  ref,
  base_ref,
});
const pr = (base: string) => event("pull_request", "refs/pull/1/merge", base);
const push = (branch: string) => event("push", `refs/heads/${branch}`);
type Event = ReturnType<typeof event>;
type Scenario = [string, Event, keyof typeof labels];
const scenarios: Scenario[] = [
  ["PR to master", pr("master"), "RUNNER_KEY_PR_MASTER"],
  ["stacked PR", pr("feature-x"), "RUNNER_KEY_PR_MASTER"],
  ["PR to release", pr("release-x.66.x"), "RUNNER_KEY_PR_RELEASE"],
  ["master push", push("master"), "RUNNER_KEY_PUSH_MASTER"],
  ["release push", push("release-x.66.x"), "RUNNER_KEY_PUSH_RELEASE"],
  ["feature push", push("auto-upgrade-backend-deps-job"), "DEFAULT_RUNNER_KEY"],
  ["tag push", event("push", "refs/tags/v0.66.1"), "DEFAULT_RUNNER_KEY"],
  ["schedule", event("schedule", "refs/heads/master"), "DEFAULT_RUNNER_KEY"],
  [
    "manual run on master",
    event("workflow_dispatch", "refs/heads/master"),
    "DEFAULT_RUNNER_KEY",
  ],
  [
    "manual run on release",
    event("workflow_dispatch", "refs/heads/release-x.66.x"),
    "DEFAULT_RUNNER_KEY",
  ],
  [
    "workflow run",
    event("workflow_run", "refs/heads/master"),
    "DEFAULT_RUNNER_KEY",
  ],
  ["issue", event("issues", "refs/heads/master"), "DEFAULT_RUNNER_KEY"],
];

function canTrigger(on: Workflow["on"], github: Event) {
  if (typeof on === "string" || Array.isArray(on)) {
    return [on].flat().includes(github.event_name);
  }
  if (!(github.event_name in on)) {
    return false;
  }
  const trigger = on[github.event_name];
  if (!trigger?.branches && !trigger?.tags) {
    return true;
  }
  const tag = github.ref.startsWith("refs/tags/");
  const patterns = tag ? trigger.tags : trigger.branches;
  const name =
    github.base_ref || github.ref.replace(/^refs\/(heads|tags)\//, "");
  return !!patterns && isMatch(name, patterns);
}

function evaluate(value: string | undefined, context: object) {
  const expression = /^\s*\$\{\{([\s\S]*?)\}\}\s*$/.exec(value ?? "");
  if (!expression) {
    return value ?? "";
  }
  const { tokens } = new Lexer(expression[1]).lex();
  const parsed = new Parser(tokens, Object.keys(context), []).parse();
  const scope: unknown = JSON.parse(JSON.stringify(context), data.reviver);
  if (!(scope instanceof data.Dictionary)) {
    throw new Error("Expected an expression context");
  }
  return new Evaluator(parsed, scope).evaluate().coerceString();
}

function gateRunner(context: object) {
  const file = "test.gate.yml";
  const jobs = Object.fromEntries(
    Object.entries(workflow(file).jobs).map(([name, job]) => [
      name,
      { outputs: { runner: evaluate(job.outputs?.runner, context) } },
    ]),
  );
  return evaluate(call(file)?.outputs?.runner?.value, { ...context, jobs });
}

const CACHE_JOBS = ["app-db-snapshots", "warm"];

function misroutedJobs({
  github,
  vars,
  general,
  files = workflows.keys(),
}: {
  github: Event;
  vars: Record<string, string>;
  general: string;
  files?: Iterable<string>;
}) {
  const context = { github, vars };
  const releaseRunner = vars.RUNNER_KEY_RELEASE || labels.DEFAULT_RUNNER_KEY;
  const errors: string[] = [];
  function visit(file: string, input: string, expected: string, path: string) {
    const { jobs } = workflow(file);
    for (const [name, job] of Object.entries(jobs)) {
      const where = `${path} > ${file}/${name}`;
      const needs = Object.fromEntries(
        [job.needs ?? []]
          .flat()
          .filter(
            (id) => jobs[id]?.uses === "./.github/workflows/test.gate.yml",
          )
          .map((id) => [id, { outputs: { runner: general } }]),
      );
      const scope = {
        ...context,
        inputs: { runner: input },
        needs,
        matrix:
          file === "e2e-tests.yml" && name === "e2e-tests"
            ? { runner: expected }
            : {},
      };
      const check = (value: string) => {
        const actual = evaluate(value, scope);
        if (actual !== expected) {
          errors.push(
            `${where}: expected ${expected}, got ${actual || "(empty)"}`,
          );
        }
      };
      const runner = job["runs-on"];
      if (
        runner?.startsWith("${{") &&
        runner !== "${{ vars.SLIM_RUNNER_KEY }}" &&
        !(file === "cache-warm.yml" && CACHE_JOBS.includes(name))
      ) {
        check(runner);
      }
      for (const step of job.steps ?? []) {
        if (step.env?.DEFAULT_RUNNER !== undefined) {
          check(step.env.DEFAULT_RUNNER);
        }
      }
      const callee = job.uses?.match(/^\.\/\.github\/workflows\/(.+)$/)?.[1];
      if (callee) {
        const arg = job.with?.runner ?? call(callee)?.inputs?.runner?.default;
        const useReleaseRunner =
          RELEASE_FILES.includes(callee) ||
          (callee === "containerize-jar.yml" && RELEASE_FILES.includes(file));
        visit(
          callee,
          evaluate(arg, scope),
          useReleaseRunner ? releaseRunner : general,
          where,
        );
      }
    }
  }

  for (const file of files) {
    if (canTrigger(workflow(file).on, github)) {
      visit(
        file,
        "",
        RELEASE_FILES.includes(file) ? releaseRunner : general,
        github.event_name,
      );
    }
  }
  return errors;
}

describe("runner routing", () => {
  it.each(scenarios)(
    "%s selects the right runner throughout the workflow chain",
    (_name, github, partition) => {
      const partitions = Object.keys(labels).filter((key) =>
        key.startsWith("RUNNER_KEY_"),
      );
      for (const unset of [
        [],
        [partition],
        ["RUNNER_KEY_RELEASE"],
        partitions,
      ]) {
        const vars: Record<string, string> = {
          ...Object.fromEntries(
            Object.entries(labels).filter(([key]) => !unset.includes(key)),
          ),
          DEFAULT_RUNNER_KEY: labels.DEFAULT_RUNNER_KEY,
        };
        const general = vars[partition] || labels.DEFAULT_RUNNER_KEY;
        const gate = gateRunner({ github, vars });
        expect(gate).toBe(general);
        expect(misroutedJobs({ github, vars, general: gate })).toEqual([]);
      }
    },
  );

  it("uses the runner selected by the gate throughout main CI", () => {
    expect(
      misroutedJobs({
        github: pr("master"),
        vars: labels,
        general: "selected-by-gate",
        files: ["run-tests.yml"],
      }),
    ).toEqual([]);
  });

  it.each(["release.yml", "pre-release.yml"])(
    "%s keeps container builds on the release runner even on PRs",
    (file) => {
      const callers = Object.values(workflow(file).jobs).filter(
        (job) => job.uses === "./.github/workflows/containerize-jar.yml",
      );
      expect(callers.length).toBeGreaterThan(0);
      for (const release of ["release", ""]) {
        const context = {
          github: pr("master"),
          vars: { ...labels, RUNNER_KEY_RELEASE: release },
        };
        for (const caller of callers) {
          const runner = evaluate(caller.with?.runner, context);
          expect(runner).toBe(release || labels.DEFAULT_RUNNER_KEY);
          const job = workflow("containerize-jar.yml").jobs.containerize;
          expect(
            evaluate(job["runs-on"], { ...context, inputs: { runner } }),
          ).toBe(runner);
        }
      }
    },
  );

  it("keeps e2e shards on the runner emitted by the matrix builder", () => {
    const builder = workflow("e2e-matrix-builder.yml").jobs["build-matrix"];
    const env = builder.steps?.find(
      (step) => step.env?.DEFAULT_RUNNER !== undefined,
    )?.env;
    expect(
      evaluate(env?.DEFAULT_RUNNER, { inputs: { runner: "selected" } }),
    ).toBe("selected");
    const shard = workflow("e2e-tests.yml").jobs["e2e-tests"];
    expect(evaluate(shard.with?.runner, { matrix: { runner: "shard" } })).toBe(
      "shard",
    );
    expect(call("e2e-test.yml")?.inputs?.runner).toMatchObject({
      required: true,
    });
    const job = workflow("e2e-test.yml").jobs["e2e-tests"];
    expect(evaluate(job["runs-on"], { inputs: { runner: "shard" } })).toBe(
      "shard",
    );
    expect(call("e2e-test.yml")?.inputs?.runner).not.toHaveProperty("default");
  });

  it.each(RELEASE_FILES)("%s keeps its release runner jobs", (file) => {
    const runners = Object.values(workflow(file).jobs)
      .filter((job) => job["runs-on"])
      .map((job) =>
        evaluate(job["runs-on"], { github: pr("master"), vars: labels }),
      );
    expect(runners).toContain(
      file === "schedule-patch.yml"
        ? labels.SLIM_RUNNER_KEY
        : labels.RUNNER_KEY_RELEASE,
    );
  });

  it("keeps the literal runner allowlist", () => {
    const literal = Array.from(workflows).flatMap(([file, { jobs }]) =>
      Object.values(jobs).flatMap((job) => {
        const runner = job["runs-on"];
        return runner && !runner.startsWith("${{")
          ? [`${file}: ${runner}`]
          : [];
      }),
    );
    expect(literal.sort()).toEqual(HARD_CODED);
  });

  it.each(CACHE_JOBS)("warms both cache providers for %s", (name) => {
    const job = workflow("cache-warm.yml").jobs[name];
    const runners = job.strategy?.matrix?.include?.map((matrix) =>
      evaluate(job["runs-on"], { matrix }),
    );
    expect(runners?.sort()).toEqual([
      "blacksmith-2vcpu-ubuntu-2604",
      "ubuntu-latest",
    ]);
  });
});
