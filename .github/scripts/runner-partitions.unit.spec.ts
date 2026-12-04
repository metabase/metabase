import { readFileSync, readdirSync, statSync } from "fs";
import { join } from "path";

import { load } from "js-yaml";

const WORKFLOWS = join(__dirname, "..", "workflows");
const ACTIONS = join(__dirname, "..", "actions");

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

// schedule-patch only has a slim job, which keeps SLIM_RUNNER_KEY.
const RELEASE_FILES_WITHOUT_DEFAULT_JOB = ["schedule-patch.yml"];

const GENERAL =
  "(github.event_name == 'pull_request' && startsWith(github.base_ref, 'release-') && (vars.RUNNER_KEY_PR_RELEASE || vars.DEFAULT_RUNNER_KEY)) || (github.event_name == 'pull_request' && !startsWith(github.base_ref, 'release-') && vars.RUNNER_KEY_PR_MASTER) || (github.event_name == 'push' && github.ref == 'refs/heads/master' && vars.RUNNER_KEY_PUSH_MASTER) || (github.event_name == 'push' && startsWith(github.ref, 'refs/heads/release-') && vars.RUNNER_KEY_PUSH_RELEASE) || vars.DEFAULT_RUNNER_KEY";
const RELEASE = "vars.RUNNER_KEY_RELEASE || vars.DEFAULT_RUNNER_KEY";
const CONTAINERIZE_JAR = `inputs.runner || ${GENERAL}`;
const CACHE_WARM_JOBS = ["app-db-snapshots", "warm"];

// Every hard-coded `runs-on` label, with the file it lives in.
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

type Job = {
  "runs-on"?: unknown;
  strategy?: { matrix?: { include?: { runner?: string }[] } };
  uses?: string;
  with?: Record<string, unknown>;
};
type WorkflowInput = {
  type?: string;
  required?: boolean;
  default?: unknown;
};
type Workflow = {
  on?: { workflow_call?: { inputs?: Record<string, WorkflowInput> } };
  jobs?: Record<string, Job>;
};

const workflowFiles = () =>
  readdirSync(WORKFLOWS).filter(
    (file) => file.endsWith(".yml") || file.endsWith(".yaml"),
  );

const readText = (file: string) => readFileSync(join(WORKFLOWS, file), "utf8");

// `js-yaml` returns `unknown`. A workflow that lacks these keys just contributes nothing.
const readWorkflow = (file: string) => load(readText(file)) as Workflow;

const jobsOf = (file: string) => Object.entries(readWorkflow(file).jobs ?? {});

const runsOn = (file: string) =>
  jobsOf(file)
    .filter(([, job]) => job["runs-on"] !== undefined)
    .map(([name, job]) => ({
      name,
      value: String(job["runs-on"]),
    }));

const unwrap = (value: unknown): string => {
  const match = /^\$\{\{ (.*) \}\}$/.exec(String(value));
  return match ? match[1] : "";
};

const DEFAULT_RUNNER_KEY_REF = "vars.DEFAULT_RUNNER_KEY";

const listFiles = (dir: string): string[] =>
  readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    return statSync(path).isDirectory() ? listFiles(path) : [path];
  });

const isHardCoded = (value: string) => !value.startsWith("${{");

// ---- Evaluator for the GitHub expression subset the workflows use ----

type Value = string | boolean | null;
type Token = { type: "str" | "op" | "id"; text: string };
type Context = {
  github: Record<string, string>;
  vars: Record<string, string>;
  inputs: Record<string, string>;
};

const tokenize = (source: string): Token[] => {
  const tokens: Token[] = [];
  const pattern = /\s*('(?:[^']|'')*'|&&|\|\||==|!=|[()!,]|[A-Za-z_][\w.-]*)/y;
  let index = 0;
  while (source.slice(index).trim() !== "") {
    pattern.lastIndex = index;
    const match = pattern.exec(source);
    if (!match) {
      break;
    }
    index = pattern.lastIndex;
    const text = match[1];
    tokens.push({
      text,
      type: text.startsWith("'")
        ? "str"
        : /^[A-Za-z_]/.test(text)
          ? "id"
          : "op",
    });
  }
  if (source.slice(index).trim() !== "") {
    throw new Error(`Cannot tokenize: ${source.slice(index)}`);
  }
  return tokens;
};

const truthy = (value: Value) =>
  value !== "" && value !== false && value !== null;

const evaluate = (source: string, context: Context): Value => {
  const tokens = tokenize(source);
  let position = 0;
  const peek = () => tokens[position]?.text;
  const take = (expected?: string) => {
    const token = tokens[position++];
    if (!token || (expected !== undefined && token.text !== expected)) {
      throw new Error(`Expected ${expected} in: ${source}`);
    }
    return token;
  };
  const lower = (value: Value) => String(value ?? "").toLowerCase();

  const or = (): Value => {
    let left = and();
    while (peek() === "||") {
      take();
      const right = and();
      left = truthy(left) ? left : right;
    }
    return left;
  };
  const and = (): Value => {
    let left = equality();
    while (peek() === "&&") {
      take();
      const right = equality();
      left = truthy(left) ? right : left;
    }
    return left;
  };
  const equality = (): Value => {
    let left = unary();
    while (peek() === "==" || peek() === "!=") {
      const op = take().text;
      const right = unary();
      const equal =
        typeof left === "string" && typeof right === "string"
          ? lower(left) === lower(right)
          : left === right;
      left = op === "==" ? equal : !equal;
    }
    return left;
  };
  const unary = (): Value => {
    if (peek() === "!") {
      take();
      return !truthy(unary());
    }
    return primary();
  };
  const primary = (): Value => {
    const token = take();
    if (token.text === "(") {
      const value = or();
      take(")");
      return value;
    }
    if (token.type === "str") {
      return token.text.slice(1, -1).replace(/''/g, "'");
    }
    if (peek() === "(") {
      take();
      const args: Value[] = [];
      while (peek() !== ")") {
        args.push(or());
        if (peek() === ",") {
          take();
        }
      }
      take(")");
      if (token.text !== "startsWith") {
        throw new Error(`Unsupported function ${token.text}`);
      }
      return lower(args[0]).startsWith(lower(args[1]));
    }
    const [root, name, ...rest] = token.text.split(".");
    if (rest.length > 0) {
      throw new Error(`Unsupported reference ${token.text}`);
    }
    const scope =
      root === "github" || root === "vars" || root === "inputs"
        ? context[root]
        : undefined;
    if (!scope) {
      throw new Error(`Unsupported reference ${token.text}`);
    }
    return scope[name] ?? "";
  };

  const result = or();
  if (position !== tokens.length) {
    throw new Error(`Trailing tokens in: ${source}`);
  }
  return result;
};

const ctx = (
  github: Record<string, string>,
  vars: Record<string, string> = {},
  inputs: Record<string, string> = {},
): Context => ({ github, vars, inputs });

const pr = (base: string): Record<string, string> => ({
  event_name: "pull_request",
  base_ref: base,
  ref: "refs/pull/1/merge",
});
const push = (ref: string) => ({ event_name: "push", ref });

const ALL_VARS = {
  DEFAULT_RUNNER_KEY: "default",
  RUNNER_KEY_PR_RELEASE: "pr-release",
  RUNNER_KEY_PR_MASTER: "pr-master",
  RUNNER_KEY_PUSH_MASTER: "push-master",
  RUNNER_KEY_PUSH_RELEASE: "push-release",
  RUNNER_KEY_RELEASE: "release",
};

describe("runner partitions: lint over workflows", () => {
  it("has workflows to lint", () => {
    expect(workflowFiles().length).toBeGreaterThan(50);
  });

  it("routes every default-runner `runs-on` through an approved expression", () => {
    const bad: string[] = [];
    for (const file of workflowFiles()) {
      const isRelease = RELEASE_FILES.includes(file);
      for (const { name, value } of runsOn(file)) {
        const expression = unwrap(value);
        const allowed =
          isHardCoded(value) ||
          expression === "vars.SLIM_RUNNER_KEY" ||
          (file === "cache-warm.yml" &&
            CACHE_WARM_JOBS.includes(name) &&
            expression === "matrix.runner") ||
          (file === "e2e-test.yml" && expression === "inputs.runner") ||
          (isRelease
            ? expression === RELEASE
            : file === "containerize-jar.yml"
              ? expression === CONTAINERIZE_JAR
              : expression === GENERAL);
        if (!allowed) {
          bad.push(`${file} / ${name}: ${value}`);
        }
      }
    }
    expect(bad).toEqual([]);
  });

  it("mentions `vars.DEFAULT_RUNNER_KEY` only inside approved expressions, anywhere in workflows and actions", () => {
    const files = [
      ...workflowFiles().map((file) => join(WORKFLOWS, file)),
      ...listFiles(ACTIONS),
    ];
    const bad: string[] = [];
    for (const path of files) {
      const name = path.slice(path.lastIndexOf("/") + 1);
      const inWorkflows = path.startsWith(WORKFLOWS);
      const approved = !inWorkflows
        ? []
        : RELEASE_FILES.includes(name)
          ? [RELEASE]
          : name === "containerize-jar.yml"
            ? [CONTAINERIZE_JAR]
            : [GENERAL];
      const rest = approved.reduce(
        (text, expression) => text.split(expression).join(""),
        readFileSync(path, "utf8"),
      );
      if (rest.includes(DEFAULT_RUNNER_KEY_REF)) {
        bad.push(path);
      }
    }
    expect(bad).toEqual([]);
  });

  it("hard-codes runner labels exactly 9 times, in the known files", () => {
    const found = workflowFiles().flatMap((file) =>
      runsOn(file)
        .filter(({ value }) => isHardCoded(value))
        .map(({ value }) => `${file}: ${value}`),
    );
    expect(found.sort()).toEqual(HARD_CODED);
    expect(found).toHaveLength(9);
  });

  it.each(CACHE_WARM_JOBS)("warms both runner providers for %s", (name) => {
    const job = readWorkflow("cache-warm.yml").jobs?.[name];
    expect(job?.["runs-on"]).toBe("${{ matrix.runner }}");
    expect(
      job?.strategy?.matrix?.include?.map(({ runner }) => runner).sort(),
    ).toEqual(["blacksmith-2vcpu-ubuntu-2604", "ubuntu-latest"]);
  });

  it("has every release workflow file", () => {
    expect(
      RELEASE_FILES.filter((file) => !workflowFiles().includes(file)),
    ).toEqual([]);
  });

  it("uses the release expression in exactly the release files with a default-runner job", () => {
    const using = workflowFiles()
      .filter((file) =>
        runsOn(file).some(({ value }) =>
          value.includes("vars.RUNNER_KEY_RELEASE"),
        ),
      )
      .sort();
    expect(using).toEqual(
      RELEASE_FILES.filter(
        (file) => !RELEASE_FILES_WITHOUT_DEFAULT_JOB.includes(file),
      ).sort(),
    );
  });

  it("keeps the e2e runner chain: matrix builder, e2e-tests, e2e-test", () => {
    const builder = readText("e2e-matrix-builder.yml");
    expect(builder).toContain(`DEFAULT_RUNNER: \${{ ${GENERAL} }}`);

    const caller = jobsOf("e2e-tests.yml").find(
      ([, job]) => job.uses === "./.github/workflows/e2e-test.yml",
    )?.[1];
    expect(caller?.with?.runner).toBe("${{ matrix.runner }}");

    const callee = readWorkflow("e2e-test.yml");
    const input = callee.on?.workflow_call?.inputs?.runner;
    expect(input?.required).toBe(true);
    expect(input).not.toHaveProperty("default");
    expect(
      runsOn("e2e-test.yml").every(
        ({ value }) => value === "${{ inputs.runner }}",
      ),
    ).toBe(true);
  });

  it("passes `runner` to containerize-jar.yml exactly from release files, as the release expression", () => {
    const callers = workflowFiles().flatMap((file) =>
      jobsOf(file)
        .filter(
          ([, job]) => job.uses === "./.github/workflows/containerize-jar.yml",
        )
        .map(([name, job]) => ({ file, name, runner: job.with?.runner })),
    );
    expect(callers.length).toBeGreaterThan(0);
    const RELEASE_VALUE = `\${{ ${RELEASE} }}`;
    expect(callers.map(({ file, runner }) => [file, runner])).toEqual(
      callers.map(({ file }) => [
        file,
        RELEASE_FILES.includes(file) ? RELEASE_VALUE : undefined,
      ]),
    );
  });

  it("declares an optional `runner` input on containerize-jar.yml defaulting to ''", () => {
    const input = readWorkflow("containerize-jar.yml").on?.workflow_call?.inputs
      ?.runner;
    expect(input).toMatchObject({ type: "string", default: "" });
    expect(input?.required).not.toBe(true);
  });
});

describe("runner partitions: expression evaluation", () => {
  const general = GENERAL;
  const release = RELEASE;

  const withoutPartitions = { DEFAULT_RUNNER_KEY: "default" };

  it.each([
    ["PR into master", pr("master"), ALL_VARS, "pr-master"],
    ["stacked PR", pr("feature-x"), ALL_VARS, "pr-master"],
    ["PR into release", pr("release-x.66.x"), ALL_VARS, "pr-release"],
    [
      "PR into release, PR_RELEASE unset, PR_MASTER set",
      pr("release-x.66.x"),
      { DEFAULT_RUNNER_KEY: "default", RUNNER_KEY_PR_MASTER: "pr-master" },
      "default",
    ],
    ["push master", push("refs/heads/master"), ALL_VARS, "push-master"],
    [
      "push release branch",
      push("refs/heads/release-x.66.x"),
      ALL_VARS,
      "push-release",
    ],
    ["push other branch", push("refs/heads/feature-x"), ALL_VARS, "default"],
    ["push tag", push("refs/tags/v0.66.1"), ALL_VARS, "default"],
    [
      "schedule",
      { event_name: "schedule", ref: "refs/heads/master" },
      ALL_VARS,
      "default",
    ],
    [
      "dispatch on master",
      { event_name: "workflow_dispatch", ref: "refs/heads/master" },
      ALL_VARS,
      "default",
    ],
    [
      "dispatch on release branch",
      { event_name: "workflow_dispatch", ref: "refs/heads/release-x.66.x" },
      ALL_VARS,
      "default",
    ],
    [
      "workflow_run",
      { event_name: "workflow_run", ref: "refs/heads/master" },
      ALL_VARS,
      "default",
    ],
    [
      "PR into master, PR_MASTER unset",
      pr("master"),
      withoutPartitions,
      "default",
    ],
    [
      "PR into release, PR_RELEASE unset",
      pr("release-x.66.x"),
      withoutPartitions,
      "default",
    ],
    [
      "push master, PUSH_MASTER unset",
      push("refs/heads/master"),
      withoutPartitions,
      "default",
    ],
    [
      "push release, PUSH_RELEASE unset",
      push("refs/heads/release-x.66.x"),
      withoutPartitions,
      "default",
    ],
  ])("general expression: %s", (_name, github, vars, expected) => {
    expect(evaluate(general, ctx(github, vars))).toBe(expected);
  });

  it.each([
    ["set", ALL_VARS, "release"],
    [
      "unset",
      { DEFAULT_RUNNER_KEY: "default", RUNNER_KEY_PR_MASTER: "pr-master" },
      "default",
    ],
  ])(
    "release expression with RUNNER_KEY_RELEASE %s",
    (_name, vars, expected) => {
      expect(evaluate(release, ctx(pr("master"), vars))).toBe(expected);
      expect(evaluate(release, ctx(push("refs/heads/master"), vars))).toBe(
        expected,
      );
    },
  );

  it.each([
    ["RUNNER_KEY_PR_RELEASE", pr("release-x.66.x")],
    ["RUNNER_KEY_PR_MASTER", pr("master")],
    ["RUNNER_KEY_PUSH_MASTER", push("refs/heads/master")],
    ["RUNNER_KEY_PUSH_RELEASE", push("refs/heads/release-x.66.x")],
  ])("falls back to the default when only %s is unset", (name, github) => {
    const vars = Object.fromEntries(
      Object.entries(ALL_VARS).filter(([key]) => key !== name),
    );
    expect(evaluate(general, ctx(github, vars))).toBe("default");
  });

  describe("containerize-jar.yml", () => {
    const callee = CONTAINERIZE_JAR;
    const callerValue = unwrap(
      jobsOf("release.yml").find(
        ([, job]) => job.uses === "./.github/workflows/containerize-jar.yml",
      )?.[1].with?.runner,
    );
    const asInput = (value: Value) => (truthy(value) ? String(value) : "");

    it("gives a release caller on a PR the default when RUNNER_KEY_RELEASE is unset", () => {
      const vars = {
        DEFAULT_RUNNER_KEY: "default",
        RUNNER_KEY_PR_MASTER: "pr-master",
      };
      const runner = evaluate(callerValue, ctx(pr("master"), vars));
      expect(
        evaluate(callee, ctx(pr("master"), vars, { runner: asInput(runner) })),
      ).toBe("default");
    });

    it("gives a release caller the release key when it is set", () => {
      const runner = evaluate(callerValue, ctx(pr("master"), ALL_VARS));
      expect(
        evaluate(
          callee,
          ctx(pr("master"), ALL_VARS, { runner: asInput(runner) }),
        ),
      ).toBe("release");
    });

    it("gives a non-release caller the event partition", () => {
      expect(
        evaluate(callee, ctx(pr("master"), ALL_VARS, { runner: "" })),
      ).toBe("pr-master");
    });
  });
});
