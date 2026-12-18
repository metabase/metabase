// Runs the specs in fixtures/ and dom-fixtures/ under jest's own runner and
// under the node:test runner in frontend/test/harness, and checks that both
// report the same results. Each fixture is a case where the two runners once
// differed, and most of them fail on purpose.
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { runOrder } from "../harness/run-order.ts";

type Runner = "jest" | "harness";

type JestJson = {
  numPassedTests: number;
  numFailedTests: number;
  numPendingTests: number;
  numTodoTests: number;
  numFailedTestSuites: number;
  snapshot: { unchecked: number; added: number };
  testResults: Array<{
    name: string;
    status: string;
    message: string;
    assertionResults: Array<{ fullName: string; status: string }>;
  }>;
};

type FileSummary = {
  status: string;
  tests: Record<string, string>;
};

const ROOT = path.resolve(__dirname, "../../..");
const FIXTURES = path.join(__dirname, "fixtures");
const DOM_FIXTURES = path.join(__dirname, "dom-fixtures");
const JEST = path.join(ROOT, "node_modules/jest/bin/jest.js");
const RUNNER = path.join(ROOT, "frontend/test/harness/jest-runner.ts");
const SEQUENCER = path.join(
  ROOT,
  "frontend/test/harness/given-order-sequencer.cjs",
);
const RUN_TIMEOUT_MS = 120_000;

// jest's own runner crashes its worker on these, so it reports only that the
// file failed. The node:test runner fails the test that caused it.
const FIXTURES_THAT_CRASH_JEST = [
  "after-all-rejection.fixture.js",
  "immediate-rejection.fixture.js",
];

// Each file leaves React stuck and fails. The node:test runner fails the test
// or hook that left React stuck, skips the later tests of the file, and runs the
// next file in a new worker. jest loads React again for each file, and fails
// the next test of the file that renders.
// The file's failure message names the culprit, unless the culprit fails with
// an error of its own.
const REACT_STUCK_CASES: ReadonlyArray<{
  fixture: string;
  message: string;
  tests: FileSummary["tests"];
}> = [
  {
    fixture: "react-stuck.fixture.js",
    message: "Maximum update depth exceeded",
    tests: {
      "leaves React inside a commit": "failed",
      "is skipped, because React cannot render": "pending",
      "a later block is skipped too": "pending",
    },
  },
  {
    fixture: "react-stuck-in-before-all.fixture.js",
    message: `A beforeAll hook left React inside a commit`,
    tests: {
      "a block fails with its beforeAll hook": "failed",
      "a later block is skipped, because React cannot render": "pending",
    },
  },
  {
    fixture: "react-stuck-in-after-all.fixture.js",
    message: `An afterAll hook left React inside a commit`,
    tests: {
      "a block passes before its afterAll hook leaves React stuck": "passed",
      "a later block is skipped, because React cannot render": "pending",
    },
  },
  {
    fixture: "react-stuck-at-load.fixture.js",
    message: "Maximum update depth exceeded",
    tests: {},
  },
  {
    fixture: "react-stuck-quietly-at-load.fixture.js",
    message: `Loading the file left React inside a commit`,
    tests: {
      "is skipped, because the file left React stuck": "pending",
      "is skipped too": "pending",
    },
  },
  {
    fixture: "react-stuck-after-file.fixture.js",
    message: `The file left React inside a commit`,
    tests: {
      "passes, and later a render leaves React stuck": "passed",
    },
  },
  {
    fixture: "react-stuck-in-passing-test.fixture.js",
    message: `"fails, because it leaves React stuck" left React inside a commit`,
    tests: {
      "fails, because it leaves React stuck": "failed",
      "is skipped, because React cannot render": "pending",
    },
  },
];

describe("the node:test runner", () => {
  it(
    "reports the same results as jest's own runner",
    () => {
      const jest = summarize(runJest("jest", ["--ci"]));
      const harness = summarize(runJest("harness", ["--ci"]));

      for (const file of FIXTURES_THAT_CRASH_JEST) {
        expect([jest[file].status, harness[file].status]).toEqual([
          "failed",
          "failed",
        ]);
        delete jest[file];
        delete harness[file];
      }
      for (const { fixture } of REACT_STUCK_CASES) {
        delete jest[fixture];
        delete harness[fixture];
      }
      expect(harness).toEqual(jest);
      // The fixture that runs last in the worker passes, so no error left
      // an earlier file.
      expect(harness["z.fixture.js"].status).toBe("passed");
    },
    RUN_TIMEOUT_MS,
  );

  it.each(REACT_STUCK_CASES)(
    "runs the next file in a new worker after $fixture leaves React stuck",
    ({ fixture, message, tests }) => {
      const { results, messages, pids } = runInGivenOrder([
        fixture,
        "after-react-stuck.fixture.js",
      ]);

      expect(results[fixture]).toEqual({ status: "failed", tests });
      expect(messages[fixture]).toContain(message);
      expect(results["after-react-stuck.fixture.js"].status).toBe("passed");
      expect(pids[1]).not.toBe(pids[0]);
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "names the earlier file when React is stuck before a file loads",
    () => {
      const { results, messages, pids } = runInGivenOrder([
        "react-stuck-between-files.fixture.js",
        "after-react-stuck.fixture.js",
        "canvas-keeper.fixture.js",
      ]);

      expect(results["react-stuck-between-files.fixture.js"].status).toBe(
        "passed",
      );
      expect(results["after-react-stuck.fixture.js"]).toEqual({
        status: "failed",
        tests: { "renders in a new worker": "pending" },
      });
      expect(messages["after-react-stuck.fixture.js"]).toContain(
        "An earlier file in this worker, frontend/test/harness-compat/dom-fixtures/react-stuck-between-files.fixture.js, left React inside a commit",
      );
      expect(pids[2]).not.toBe(pids[1]);
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "runs the next file in a new worker after a file fails to load, and lists the earlier files in CI",
    () => {
      const { results, pids, stderr } = runInGivenOrder(
        [
          "after-react-stuck.fixture.js",
          "load-error.fixture.js",
          "canvas-keeper.fixture.js",
        ],
        { CI: "1" },
      );

      expect(results["load-error.fixture.js"].status).toBe("failed");
      expect(results["canvas-keeper.fixture.js"].status).toBe("passed");
      expect(pids[1]).toBe(pids[0]);
      expect(pids[2]).not.toBe(pids[1]);
      expect(stderr).toContain(
        [
          "::group::frontend/test/harness-compat/dom-fixtures/load-error.fixture.js ran after 1 file in its worker",
          "frontend/test/harness-compat/dom-fixtures/after-react-stuck.fixture.js",
          "::endgroup::",
        ].join("\n"),
      );
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "keeps the canvas mocks of an earlier file through jest.resetAllMocks, until the file uses them",
    () => {
      const files = [
        "canvas-keeper.fixture.js",
        "canvas-reset.fixture.js",
        "canvas-used-then-reset.fixture.js",
      ];
      const { results, pids } = runInGivenOrder(files);

      for (const file of files) {
        expect(results[file].status).toBe("passed");
      }
      expect(new Set(pids).size).toBe(1);
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "lets the promise chains of a test run as far as jest does between its hooks",
    () => {
      const spec = fixture("microtask-depth.fixture.js");
      const depthsOf = (output: string) =>
        output.match(/microtask depth at [^:]+: \d+/g);

      const jestDepths = depthsOf(runJestOutput("jest", [spec]));
      expect(jestDepths).toHaveLength(10);
      expect(depthsOf(runJestOutput("harness", [spec]))).toEqual(jestDepths);
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "applies the --testTimeout option",
    () => {
      const args = ["--testTimeout=25", fixture("slow.fixture.js")];
      expect(runJest("harness", args).numFailedTests).toBe(1);
      expect(runJest("jest", args).numFailedTests).toBe(1);
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "prints a file's console output unless the run is silent",
    () => {
      const spec = fixture("console-output.fixture.js");
      for (const runner of ["jest", "harness"] as const) {
        const printed = runJestOutput(runner, [spec]);
        expect(printed).toContain("console output while the file loads");
        expect(printed).toContain("console output of a passing test");
        const silent = runJestOutput(runner, ["--silent", spec]);
        expect(silent).not.toContain("console output");
        expect(silent).not.toContain("● Console");
      }
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "keeps the snapshots of the tests that -t skips",
    () => {
      const args = ["--ci", "-t", "first", fixture("snapshots.fixture.js")];
      for (const runner of ["jest", "harness"] as const) {
        const result = runJest(runner, args);
        expect(result.numFailedTestSuites).toBe(0);
        expect(result.snapshot.unchecked).toBe(0);
      }
    },
    RUN_TIMEOUT_MS,
  );

  it(
    "removes an obsolete snapshot with -u",
    () => {
      for (const runner of ["jest", "harness"] as const) {
        const directory = fs.mkdtempSync(path.join(FIXTURES, "tmp-"));
        try {
          const spec = writeSpecWithAnObsoleteSnapshot(directory);
          runJest(runner, ["-u", spec]);
          const snapshots = fs.readFileSync(snapshotFileOf(spec), "utf8");
          expect(snapshots).toContain("exports[`first 1`]");
          expect(snapshots).not.toContain("exports[`second 1`]");
        } finally {
          fs.rmSync(directory, { recursive: true, force: true });
        }
      }
    },
    RUN_TIMEOUT_MS,
  );
});

describe("runOrder", () => {
  const JEST_SEQUENCER =
    "/repo/node_modules/@jest/test-sequencer/build/index.js";
  const OWN_SEQUENCER = "/repo/frontend/test/harness/given-order-sequencer.cjs";
  const largeRun = Array.from(
    { length: 101 },
    (_, index) => `/f${100 - index}`,
  );

  it("keeps jest's order in a small run", () => {
    const files = ["/b", "/a"];
    expect(
      runOrder(files, { maxWorkers: 1, testSequencer: JEST_SEQUENCER }),
    ).toEqual(["/b", "/a"]);
  });

  it("runs a large run in path order", () => {
    expect(
      runOrder(largeRun, { maxWorkers: 1, testSequencer: JEST_SEQUENCER }),
    ).toEqual([...largeRun].sort());
  });

  it("keeps the order of a test sequencer of the user's own in a large run", () => {
    expect(
      runOrder(largeRun, { maxWorkers: 1, testSequencer: OWN_SEQUENCER }),
    ).toEqual(largeRun);
  });
});

// jest's own runner keeps up to 20 fast files in its own process, where an
// unhandled rejection ends the whole run. Without a cache it has no timings,
// so it uses its workers. The node:test runner gets one worker for each
// project, so that a file that changes shared state runs before the file that
// checks it. jest runs the larger file first.
function runJest(
  runner: Runner,
  args: string[],
  environment: NodeJS.ProcessEnv = {},
): JestJson & { stderr: string } {
  const outputFile = path.join(
    os.tmpdir(),
    `harness-compat-${process.pid}-${runner}-${Date.now()}.json`,
  );
  const runnerArgs =
    runner === "jest"
      ? ["--no-cache", "--maxWorkers=2"]
      : [`--runner=${RUNNER}`, "--maxWorkers=1"];
  // The printed output can pass spawnSync's buffer limit, so stderr goes to a
  // file, which explains a run that wrote no results.
  const errorLog = `${outputFile}.stderr`;
  const errorLogFd = fs.openSync(errorLog, "w");
  const { error } = spawnSync(
    process.execPath,
    [
      JEST,
      "--selectProjects",
      "harness-compat",
      "harness-compat-dom",
      `--roots=${FIXTURES}`,
      `--roots=${DOM_FIXTURES}`,
      ...runnerArgs,
      ...args,
      "--json",
      `--outputFile=${outputFile}`,
    ],
    {
      cwd: ROOT,
      env: { ...cleanEnvironment(), ...environment },
      stdio: ["ignore", "ignore", errorLogFd],
      timeout: RUN_TIMEOUT_MS,
    },
  );
  fs.closeSync(errorLogFd);
  try {
    if (error) {
      throw error;
    }
    if (!fs.existsSync(outputFile)) {
      throw new Error(
        `jest wrote no results. The end of its stderr:\n${fs.readFileSync(errorLog, "utf8").slice(-4000)}`,
      );
    }
    return {
      ...JSON.parse(fs.readFileSync(outputFile, "utf8")),
      stderr: fs.readFileSync(errorLog, "utf8"),
    };
  } finally {
    fs.rmSync(outputFile, { force: true });
    fs.rmSync(errorLog, { force: true });
  }
}

function runJestOutput(runner: Runner, args: string[]): string {
  const runnerArgs =
    runner === "jest" ? ["--no-cache"] : [`--runner=${RUNNER}`];
  const { error, stdout, stderr } = spawnSync(
    process.execPath,
    [
      JEST,
      "--selectProjects",
      "harness-compat",
      "harness-compat-dom",
      `--roots=${FIXTURES}`,
      `--roots=${DOM_FIXTURES}`,
      "--maxWorkers=2",
      ...runnerArgs,
      ...args,
    ],
    {
      cwd: ROOT,
      encoding: "utf8",
      env: cleanEnvironment(),
      timeout: RUN_TIMEOUT_MS,
    },
  );
  if (error) {
    throw error;
  }
  return stdout + stderr;
}

// Runs dom fixtures on the node:test runner in the given order, checks that
// order, and returns their results and the process that ran each one.
function runInGivenOrder(
  files: readonly string[],
  environment: NodeJS.ProcessEnv = {},
): {
  results: Record<string, FileSummary>;
  messages: Record<string, string>;
  pids: string[];
  stderr: string;
} {
  const paths = files.map((file) => path.join(DOM_FIXTURES, file));
  const runLog = path.join(
    os.tmpdir(),
    `harness-compat-runs-${process.pid}-${Date.now()}.log`,
  );
  try {
    const result = runJest(
      "harness",
      [`--testSequencer=${SEQUENCER}`, ...paths],
      {
        NT_FILE_ORDER: JSON.stringify(paths),
        HARNESS_COMPAT_RUN_LOG: runLog,
        ...environment,
      },
    );
    const messages = Object.fromEntries(
      result.testResults.map((file) => [
        path.basename(file.name),
        file.message,
      ]),
    );
    const runs = fs
      .readFileSync(runLog, "utf8")
      .trim()
      .split("\n")
      .map((line) => {
        const [file, pid] = line.split(" ");
        return { file, pid };
      });
    expect(runs.map(({ file }) => file)).toEqual(files);
    return {
      results: summarize(result),
      messages,
      pids: runs.map(({ pid }) => pid),
      stderr: result.stderr,
    };
  } finally {
    fs.rmSync(runLog, { force: true });
  }
}

// The run of this spec sets variables for its own workers, such as the time
// limit, which the inner runs must not inherit.
function cleanEnvironment(): NodeJS.ProcessEnv {
  const environment: NodeJS.ProcessEnv = { HARNESS_COMPAT: "1" };
  for (const [key, value] of Object.entries(process.env)) {
    if (!key.startsWith("NT_") && !key.startsWith("JEST_")) {
      environment[key] = value;
    }
  }
  return environment;
}

function summarize(result: JestJson): Record<string, FileSummary> {
  return Object.fromEntries(
    result.testResults.map((file) => [
      path.basename(file.name),
      {
        status: file.status,
        tests: Object.fromEntries(
          file.assertionResults.map((test) => [test.fullName, test.status]),
        ),
      },
    ]),
  );
}

function fixture(name: string): string {
  return path.join(FIXTURES, name);
}

function writeSpecWithAnObsoleteSnapshot(directory: string): string {
  const spec = path.join(directory, "obsolete-snapshot.fixture.js");
  fs.writeFileSync(
    spec,
    'test("first", () => {\n  expect("first").toMatchSnapshot();\n});\n',
  );
  fs.mkdirSync(path.dirname(snapshotFileOf(spec)));
  fs.copyFileSync(
    path.join(FIXTURES, "__snapshots__/snapshots.fixture.js.snap"),
    snapshotFileOf(spec),
  );
  return spec;
}

function snapshotFileOf(spec: string): string {
  return path.join(
    path.dirname(spec),
    "__snapshots__",
    `${path.basename(spec)}.snap`,
  );
}
