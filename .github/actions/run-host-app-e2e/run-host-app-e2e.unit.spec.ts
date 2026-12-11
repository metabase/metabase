import { spawn, spawnSync } from "node:child_process";
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { reconcileVariantRun } from "./reconcile";

const ACTION_DIR = __dirname;
const RUN_SH = join(ACTION_DIR, "run.sh");
const SUMMARIZE_SH = join(ACTION_DIR, "summarize.sh");

function isProcessGroupAlive(pid: number): boolean {
  try {
    process.kill(-pid, 0);
    return true;
  } catch {
    return false;
  }
}

function waitForFile(filePath: string, timeoutMs = 5000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  return new Promise((resolve, reject) => {
    const poll = () => {
      if (existsSync(filePath)) {
        resolve();
        return;
      }
      if (Date.now() >= deadline) {
        reject(new Error(`Timed out waiting for ${filePath}`));
        return;
      }
      setTimeout(poll, 25);
    };
    poll();
  });
}

function writeExecutable(filePath: string, content: string): void {
  writeFileSync(filePath, content, "utf8");
  chmodSync(filePath, 0o755);
}

function createHarness() {
  const root = mkdtempSync(join(tmpdir(), "run-host-app-e2e-"));
  const workdir = join(root, "work");
  const runnerTemp = join(root, "runner-temp");
  const binDir = join(root, "bin");
  const githubOutput = join(root, "github-output");
  const targetQuarantine = join(workdir, "target/quarantine-failures.jsonl");

  mkdirSync(workdir, { recursive: true });
  mkdirSync(runnerTemp, { recursive: true });
  mkdirSync(binDir, { recursive: true });
  writeFileSync(githubOutput, "", "utf8");

  const realNode = process.execPath;

  // Stub `npx` for `start-ci.ts` so tests can spawn a detached process group and
  // record its PID without booting a real host app.
  writeExecutable(
    join(binDir, "npx"),
    `#!${realNode}
const { spawn } = require("node:child_process");
const { writeFileSync } = require("node:fs");

if (process.env.STUB_START_MODE === "spawn-host") {
  const child = spawn("${realNode}", ["-e", "setInterval(() => {}, 1000)"], {
    detached: true,
    stdio: "ignore",
  });
  if (process.env.HOST_APP_PID_FILE && child.pid) {
    writeFileSync(process.env.HOST_APP_PID_FILE, String(child.pid));
  }
  child.unref();
}
process.exit(0);
`,
  );

  // Stub `node`: intercept `run_cypress_ci.js` with test scenarios and pass
  // everything else (including `reconcile.js`) through to the real Node binary.
  writeExecutable(
    join(binDir, "node"),
    `#!${realNode}
const { spawnSync } = require("node:child_process");
const { appendFileSync, mkdirSync, writeFileSync } = require("node:fs");
const { dirname, join } = require("node:path");

const args = process.argv.slice(2);
if (args[0] !== "e2e/runner/run_cypress_ci.js") {
  const res = spawnSync("${realNode}", args, { stdio: "inherit" });
  process.exit(res.status ?? 1);
}

if (process.env.STUB_RECORD_LABEL_FILE) {
  writeFileSync(
    process.env.STUB_RECORD_LABEL_FILE,
    process.env.HOST_APP_LABEL ?? "",
  );
}

const mode = process.env.STUB_CYPRESS_MODE || "pass";
const artifactDir = process.env.CYPRESS_ARTIFACT_DIR;
const resultFile = process.env.CYPRESS_RESULT_FILE;
const quarantineFile = process.env.QUARANTINE_FAILURES_FILE;

const writeResult = (summary) => {
  mkdirSync(dirname(resultFile), { recursive: true });
  writeFileSync(resultFile, JSON.stringify(summary) + "\\n");
};

const writeShot = (name) => {
  const dir = join(artifactDir, "screenshots");
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(dir, name), "png-bytes");
};

const writeQuarantine = (line) => {
  mkdirSync(dirname(quarantineFile), { recursive: true });
  appendFileSync(quarantineFile, line + "\\n");
};

if (mode === "pass") {
  writeShot("pass-leftover.png");
  writeResult({ status: "finished", totalTests: 4, totalFailed: 0, hasSpecError: false });
  process.exit(0);
}

if (mode === "fail-complete") {
  writeShot("fail.png");
  writeQuarantine(
    JSON.stringify({
      test_name: "renders interactive question",
      test_path: "suite (" + process.env.HOST_APP_LABEL + ")",
      file_path: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
    }),
  );
  writeResult({ status: "finished", totalTests: 4, totalFailed: 1, hasSpecError: false });
  process.exit(1);
}

if (mode === "crash-after-record") {
  writeShot("crash.png");
  writeQuarantine(
    JSON.stringify({
      test_name: "renders interactive question",
      test_path: "suite (" + process.env.HOST_APP_LABEL + ")",
      file_path: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
    }),
  );
  // Crash before writing CYPRESS_RESULT_FILE.
  process.exit(1);
}

if (mode === "truncated-quarantine") {
  writeShot("truncated.png");
  writeQuarantine('{"test_name":"renders interactive');
  writeResult({ status: "finished", totalTests: 4, totalFailed: 1, hasSpecError: false });
  process.exit(1);
}

if (mode === "spec-error") {
  writeQuarantine(
    JSON.stringify({
      test_name: "compatibility.cy.spec.ts",
      test_path: process.env.HOST_APP_LABEL,
      file_path: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
    }),
  );
  writeResult({ status: "finished", totalTests: 0, totalFailed: 1, hasSpecError: true });
  process.exit(1);
}

if (mode === "hang-after-screenshot") {
  writeShot("timeout.png");
  if (process.env.STUB_READY_FILE) {
    writeFileSync(process.env.STUB_READY_FILE, "ready");
  }
  setInterval(() => {}, 1000);
}
`,
  );

  const baseEnv = (extra: Record<string, string> = {}) => ({
    ...process.env,
    PATH: `${binDir}:${process.env.PATH ?? ""}`,
    RUNNER_TEMP: runnerTemp,
    QUARANTINE_FAILURES_FILE: targetQuarantine,
    GITHUB_OUTPUT: githubOutput,
    CLIENT_PORT: "59999",
    ...extra,
  });

  const runVariant = (
    suite: string,
    environment: string,
    extraEnv: Record<string, string> = {},
  ) =>
    spawnSync(RUN_SH, [], {
      cwd: workdir,
      encoding: "utf8",
      env: baseEnv({
        SUITE: suite,
        HOST_APP_ENVIRONMENT: environment,
        ...extraEnv,
      }),
    });

  const summarize = (expectedRuns: number) => {
    writeFileSync(githubOutput, "", "utf8");
    const res = spawnSync(SUMMARIZE_SH, [], {
      cwd: workdir,
      encoding: "utf8",
      env: baseEnv({ EXPECTED_RUNS: String(expectedRuns) }),
    });
    const outputs = Object.fromEntries(
      readFileSync(githubOutput, "utf8")
        .trim()
        .split("\n")
        .filter(Boolean)
        .map((line) => line.split("=")),
    );
    return { res, outputs };
  };

  return {
    root,
    workdir,
    runnerTemp,
    targetQuarantine,
    baseEnv,
    runVariant,
    summarize,
    cleanup: () => rmSync(root, { recursive: true, force: true }),
  };
}

describe("reconcileVariantRun", () => {
  let dir: string;

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "reconcile-variant-"));
  });

  afterEach(() => {
    rmSync(dir, { recursive: true, force: true });
  });

  it("marks a completed failure as failed and appends validated records", () => {
    const resultFile = join(dir, "result.json");
    const comboFile = join(dir, "combo.jsonl");
    const targetFile = join(dir, "target.jsonl");

    writeFileSync(
      resultFile,
      JSON.stringify({
        status: "finished",
        totalTests: 4,
        totalFailed: 1,
        hasSpecError: false,
      }),
    );
    writeFileSync(
      comboFile,
      `${JSON.stringify({
        test_name: "renders",
        test_path: "suite",
        file_path: "spec.ts",
      })}\n`,
    );

    const outcome = reconcileVariantRun({
      exitCode: 1,
      resultFile,
      comboQuarantineFile: comboFile,
      targetQuarantineFile: targetFile,
    });

    expect(outcome).toEqual({ status: "failed" });
    expect(readFileSync(targetFile, "utf8").trim().split("\n")).toHaveLength(1);
  });

  it("marks incomplete when Cypress exited nonzero without writing a result summary", () => {
    const comboFile = join(dir, "combo.jsonl");
    const targetFile = join(dir, "target.jsonl");

    writeFileSync(
      comboFile,
      `${JSON.stringify({
        test_name: "renders",
        test_path: "suite",
        file_path: "spec.ts",
      })}\n`,
    );

    const outcome = reconcileVariantRun({
      exitCode: 1,
      resultFile: join(dir, "missing.json"),
      comboQuarantineFile: comboFile,
      targetQuarantineFile: targetFile,
    });

    expect(outcome.status).toBe("incomplete");
    expect(existsSync(targetFile)).toBe(false);
  });

  it("marks incomplete when Cypress returned status=failed even if quarantine records exist", () => {
    const resultFile = join(dir, "result.json");
    const comboFile = join(dir, "combo.jsonl");
    const targetFile = join(dir, "target.jsonl");

    writeFileSync(
      resultFile,
      JSON.stringify({
        status: "failed",
        totalTests: 0,
        totalFailed: 0,
        hasSpecError: false,
      }),
    );
    writeFileSync(
      comboFile,
      `${JSON.stringify({
        test_name: "renders",
        test_path: "suite",
        file_path: "spec.ts",
      })}\n`,
    );

    const outcome = reconcileVariantRun({
      exitCode: 1,
      resultFile,
      comboQuarantineFile: comboFile,
      targetQuarantineFile: targetFile,
    });

    expect(outcome.status).toBe("incomplete");
    expect(existsSync(targetFile)).toBe(false);
  });

  it("marks incomplete when quarantine record count does not match totalFailed", () => {
    const resultFile = join(dir, "result.json");
    const comboFile = join(dir, "combo.jsonl");
    const targetFile = join(dir, "target.jsonl");

    writeFileSync(
      resultFile,
      JSON.stringify({
        status: "finished",
        totalTests: 4,
        totalFailed: 2,
        hasSpecError: false,
      }),
    );
    writeFileSync(
      comboFile,
      `${JSON.stringify({
        test_name: "only one recorded",
        test_path: "suite",
        file_path: "spec.ts",
      })}\n`,
    );

    const outcome = reconcileVariantRun({
      exitCode: 1,
      resultFile,
      comboQuarantineFile: comboFile,
      targetQuarantineFile: targetFile,
    });

    expect(outcome.status).toBe("incomplete");
    expect(existsSync(targetFile)).toBe(false);
  });
});

describe("run-host-app-e2e shell workflow", () => {
  it("distinguishes a completed quarantined failure from a post-record crash and truncated records", () => {
    const completeHarness = createHarness();
    try {
      const labelFile = join(completeHarness.root, "label.txt");
      const failRes = completeHarness.runVariant(
        "vite-6-host-app-e2e",
        "production",
        {
          STUB_CYPRESS_MODE: "fail-complete",
          STUB_RECORD_LABEL_FILE: labelFile,
        },
      );
      expect(failRes.status).toBe(1);
      expect(readFileSync(labelFile, "utf8")).toBe(
        "vite-6-host-app-e2e - production",
      );

      const { outputs } = completeHarness.summarize(1);
      expect(outputs).toEqual({ failed: "true", incomplete: "false" });
      expect(
        readFileSync(completeHarness.targetQuarantine, "utf8")
          .trim()
          .split("\n"),
      ).toHaveLength(1);
    } finally {
      completeHarness.cleanup();
    }

    const crashHarness = createHarness();
    try {
      const crashRes = crashHarness.runVariant(
        "vite-6-host-app-e2e",
        "production",
        { STUB_CYPRESS_MODE: "crash-after-record" },
      );
      expect(crashRes.status).toBe(1);

      const { outputs } = crashHarness.summarize(1);
      expect(outputs).toEqual({ failed: "true", incomplete: "true" });
      expect(existsSync(crashHarness.targetQuarantine)).toBe(false);
    } finally {
      crashHarness.cleanup();
    }

    const mixedHarness = createHarness();
    try {
      mixedHarness.runVariant("vite-6-host-app-e2e", "production", {
        STUB_CYPRESS_MODE: "fail-complete",
      });
      mixedHarness.runVariant("vite-6-host-app-e2e", "development", {
        STUB_CYPRESS_MODE: "truncated-quarantine",
      });

      const { outputs } = mixedHarness.summarize(2);
      expect(outputs).toEqual({ failed: "true", incomplete: "true" });
      expect(
        readFileSync(mixedHarness.targetQuarantine, "utf8").trim().split("\n"),
      ).toHaveLength(1);
    } finally {
      mixedHarness.cleanup();
    }

    const specErrHarness = createHarness();
    try {
      specErrHarness.runVariant("vite-6-host-app-e2e", "production", {
        STUB_CYPRESS_MODE: "spec-error",
      });

      const { outputs } = specErrHarness.summarize(1);
      expect(outputs).toEqual({ failed: "true", incomplete: "true" });
      expect(existsSync(specErrHarness.targetQuarantine)).toBe(false);
    } finally {
      specErrHarness.cleanup();
    }
  });

  it("preserves screenshots and reaps the detached host process group on cancellation", async () => {
    const harness = createHarness();
    let hostPid: number | null = null;
    try {
      const readyFile = join(harness.root, "cypress-ready");
      const pidFile = join(
        harness.runnerTemp,
        "host-app-pids/vite-6-host-app-e2e-production.pid",
      );

      const child = spawn(RUN_SH, [], {
        cwd: harness.workdir,
        env: harness.baseEnv({
          SUITE: "vite-6-host-app-e2e",
          HOST_APP_ENVIRONMENT: "production",
          STUB_START_MODE: "spawn-host",
          STUB_CYPRESS_MODE: "hang-after-screenshot",
          STUB_READY_FILE: readyFile,
        }),
      });

      await waitForFile(readyFile);
      hostPid = Number(readFileSync(pidFile, "utf8").trim());
      expect(Number.isInteger(hostPid) && hostPid > 0).toBe(true);
      expect(isProcessGroupAlive(hostPid)).toBe(true);

      const exitCode = await new Promise<number | null>((resolve) => {
        child.once("exit", (code) => resolve(code));
        child.kill("SIGTERM");
      });

      expect(exitCode).not.toBe(0);
      expect(isProcessGroupAlive(hostPid)).toBe(false);
      hostPid = null;

      const timedOutShot = join(
        harness.workdir,
        "cypress-artifacts/vite-6-host-app-e2e-production/screenshots/timeout.png",
      );
      expect(existsSync(timedOutShot)).toBe(true);

      // Running the next variant must not delete the cancelled variant's screenshot.
      const nextRes = harness.runVariant("vite-6-host-app-e2e", "development", {
        STUB_CYPRESS_MODE: "pass",
      });
      expect(nextRes.status).toBe(0);
      expect(existsSync(timedOutShot)).toBe(true);

      const { outputs } = harness.summarize(2);
      expect(outputs).toEqual({ failed: "true", incomplete: "true" });
    } finally {
      if (hostPid && isProcessGroupAlive(hostPid)) {
        try {
          process.kill(-hostPid, "SIGKILL");
        } catch {}
      }
      harness.cleanup();
    }
  });

  it("reaps an orphaned host process group left by a hard-killed previous variant", () => {
    const harness = createHarness();
    let orphanPid: number | null = null;
    try {
      const orphan = spawn(
        process.execPath,
        ["-e", "setInterval(() => {}, 1000)"],
        {
          detached: true,
          stdio: "ignore",
        },
      );
      orphan.unref();
      orphanPid = orphan.pid ?? null;
      expect(orphanPid).not.toBeNull();
      expect(isProcessGroupAlive(orphanPid!)).toBe(true);

      const pidDir = join(harness.runnerTemp, "host-app-pids");
      mkdirSync(pidDir, { recursive: true });
      writeFileSync(
        join(pidDir, "next-16-app-router-host-app-e2e-production.pid"),
        String(orphanPid),
      );

      const nextRes = harness.runVariant(
        "next-16-app-router-host-app-e2e",
        "development",
        { STUB_CYPRESS_MODE: "pass" },
      );
      expect(nextRes.status).toBe(0);
      expect(isProcessGroupAlive(orphanPid!)).toBe(false);
      orphanPid = null;
    } finally {
      if (orphanPid && isProcessGroupAlive(orphanPid)) {
        try {
          process.kill(-orphanPid, "SIGKILL");
        } catch {}
      }
      harness.cleanup();
    }
  });
});
