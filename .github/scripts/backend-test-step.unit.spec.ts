import { spawnSync } from "child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "fs";
import { tmpdir } from "os";
import { join } from "path";

import { load } from "js-yaml";

const BACKEND = join(__dirname, "..", "workflows", "backend.yml");

type Step = { id?: string; run?: string; env?: Record<string, string> };
type Workflow = { jobs?: Record<string, { steps?: Step[] } | undefined> };

const testStep = () => {
  // js-yaml returns `unknown`; this is the slice of the workflow schema read here.
  const workflow = load(readFileSync(BACKEND, "utf8")) as Workflow;
  const step = workflow.jobs?.["be-tests"]?.steps?.find(
    ({ id }) => id === "run-java-tests",
  );
  if (!step?.run) {
    throw new Error("backend.yml has no run-java-tests step");
  }
  return step.run;
};

// Replaces the expressions that GitHub fills in, and fails on one it does not know.
const fillIn = (script: string, values: Record<string, string>) =>
  script.replace(/\$\{\{\s*(.*?)\s*\}\}/g, (_, expression: string) => {
    if (!(expression in values)) {
      throw new Error(`No value for ${expression}`);
    }
    return values[expression];
  });

describe("the step that runs the backend tests", () => {
  let dir: string;

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "backend-step-"));
    ["bin", "target", ".github/scripts"].forEach((path) =>
      mkdirSync(join(dir, path), { recursive: true }),
    );
    const print = (name: string) =>
      `#!/usr/bin/env bash\necho "${name} [$CLOJURE_ALIASES]" "$@"\n`;
    writeFileSync(join(dir, "bin/clojure"), print("one JVM"), { mode: 0o755 });
    writeFileSync(
      join(dir, ".github/scripts/run-backend-test-copies.sh"),
      print("copies"),
      { mode: 0o755 },
    );
  });

  afterEach(() => {
    rmSync(dir, { recursive: true, force: true });
  });

  const run = (attempt: string, copies: string) =>
    spawnSync(
      "bash",
      [
        "-e",
        "-c",
        fillIn(testStep(), {
          "matrix.job.edition": "ee",
          "env.__ADDITIONAL_EXCLUDED_TAG__": ":x",
          "matrix.job.test-args": ":partition/total 2",
          "github.run_attempt": attempt,
        }),
      ],
      {
        cwd: dir,
        encoding: "utf8",
        env: {
          PATH: `${join(dir, "bin")}:${process.env.PATH}`,
          NODE_ENV: "test",
          GITHUB_OUTPUT: join(dir, "output"),
          PROFILE_TESTS: "false",
          ONLY_TESTS: "",
          TEST_COPIES: copies,
        },
      },
    ).stdout;

  const ALL = ":exclude-tags [:mb/driver-tests :x] :partition/total 2";

  it("runs one JVM when the job has no copies", () => {
    expect(run("1", "")).toBe(`one JVM [] -X:dev:ci:test:ee:ee-dev ${ALL}\n`);
  });

  it("runs copies with the same tests when the job has them", () => {
    expect(run("1", "3")).toBe(`copies [dev:ci:test:ee:ee-dev] ${ALL}\n`);
  });

  it("re-runs a list of failed tests in one JVM", () => {
    writeFileSync(join(dir, "target/failed-tests"), "[a/b]");
    expect(run("2", "3")).toContain(
      "one JVM [] -X:dev:ci:test:ee:ee-dev :only [a/b]\n",
    );
  });

  it("re-runs everything in copies when there is no such list", () => {
    expect(run("2", "3")).toBe(`copies [dev:ci:test:ee:ee-dev] ${ALL}\n`);
  });
});
