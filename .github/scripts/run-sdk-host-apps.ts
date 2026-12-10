import { type ChildProcess, execFileSync, spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  appendFileSync,
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  renameSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";

import { HOST_APP_SETUP_CONFIGS } from "../../e2e/runner/embedding-sdk/host-apps/constants/host-app-setup-configs.js";
import type { NormalizedTest } from "../../release/ci-conductor/src/contract.ts";
import { reportTestFailures } from "../../release/ci-conductor/src/transport.ts";
import { toNumber } from "../../release/ci-conductor/src/util.ts";

const DEFAULT_READY_TIMEOUT_MS = 5 * 60 * 1000;
const DEFAULT_TEST_TIMEOUT_MS = 5 * 60 * 1000;
const DEFAULT_TOTAL_BUDGET_MS = 35 * 60 * 1000;
const DEFAULT_POLL_INTERVAL_MS = 2_000;
const DEFAULT_TERM_TIMEOUT_MS = 10_000;
const DEFAULT_KILL_TIMEOUT_MS = 5_000;
const DEFAULT_REQUEST_TIMEOUT_MS = 5_000;
const SIGNAL_SHUTDOWN_TIMEOUT_MS = 2_000;
const PROCESS_TOKEN_ENV = "SDK_HOST_APP_PROCESS_TOKEN";
const VALID_ENVIRONMENTS = new Set(["production", "development"]);

export type HostAppCombination = {
  suite: string;
  environment: string;
  appRunCommand: string;
  appCwd: string;
  appEnv: Record<string, string>;
  port: number;
  testCommand: string[];
  testEnv?: Record<string, string>;
};

export type RunSdkHostAppsOptions = {
  combinations: HostAppCombination[];
  workspaceDir: string;
  quarantineFailuresFile: string;
  githubOutputPath?: string;
  attempt: number;
  ciConductorTestSuite: string;
  ciConductorDryRun: boolean;
  readyTimeoutMs?: number;
  testTimeoutMs?: number;
  totalBudgetMs?: number;
  pollIntervalMs?: number;
  termTimeoutMs?: number;
  killTimeoutMs?: number;
  requestTimeoutMs?: number;
};

export type RunSdkHostAppsResult = {
  failedRuns: string[];
  incomplete: boolean;
  recoveredPasses: NormalizedTest[];
};

type CypressFinishedResult = {
  status: "finished";
  totalFailed: number;
  totalTests: number;
};

type TestRunOutcome = {
  code: number | null;
  signal: NodeJS.Signals | null;
  timedOut: boolean;
  spawnError: Error | null;
  stoppedCleanly: boolean;
};

function sleep(ms: number): Promise<void> {
  return new Promise((resolvePromise) => setTimeout(resolvePromise, ms));
}

function getErrorCode(error: unknown): string | undefined {
  return typeof error === "object" &&
    error !== null &&
    "code" in error &&
    typeof error.code === "string"
    ? error.code
    : undefined;
}

function isProcessGroupAlive(pid: number): boolean {
  try {
    process.kill(-pid, 0);
    return true;
  } catch {
    return false;
  }
}

function signalPid(pid: number, signal: NodeJS.Signals): void {
  try {
    process.kill(pid, signal);
  } catch (error) {
    const code = getErrorCode(error);
    if (code !== "ESRCH" && code !== "EPERM") {
      throw error;
    }
  }
}

function signalProcessGroup(pid: number, signal: NodeJS.Signals): void {
  try {
    process.kill(-pid, signal);
  } catch (error) {
    const code = getErrorCode(error);
    if (code !== "ESRCH" && code !== "EPERM") {
      throw error;
    }
  }
}

// Find any live child/descendant carrying our unique per-launch env token,
// including detached workers that escaped the root process group via setsid().
function findOwnedProcessIds(token: string): number[] {
  const marker = `${PROCESS_TOKEN_ENV}=${token}`;
  const pids: number[] = [];

  if (process.platform === "linux") {
    let entries: string[];
    try {
      entries = readdirSync("/proc");
    } catch {
      return [];
    }
    for (const entry of entries) {
      if (!/^\d+$/.test(entry)) {
        continue;
      }
      const pid = Number(entry);
      if (pid === process.pid) {
        continue;
      }
      try {
        const environ = readFileSync(`/proc/${entry}/environ`, "utf8");
        if (environ.split("\0").includes(marker)) {
          pids.push(pid);
        }
      } catch {
        // Process vanished or belongs to another UID.
      }
    }
    return pids;
  }

  if (process.platform === "darwin") {
    try {
      const output = execFileSync("ps", ["eww", "-x"], {
        encoding: "utf8",
        maxBuffer: 32 * 1024 * 1024,
      });
      const markerPattern = new RegExp(`(?:^|\\s)${marker}(?:\\s|$)`);
      for (const line of output.split("\n")) {
        if (!markerPattern.test(line)) {
          continue;
        }
        const columns = line.trimStart().split(/\s+/);
        const pid = Number(columns[0]);
        const stat = columns[2] ?? "";
        if (
          Number.isSafeInteger(pid) &&
          pid > 0 &&
          pid !== process.pid &&
          !stat.startsWith("Z")
        ) {
          pids.push(pid);
        }
      }
    } catch {
      return [];
    }
  }

  return pids;
}

function signalOwnedProcesses(
  rootPid: number | undefined,
  token: string | undefined,
  signal: NodeJS.Signals,
): void {
  if (rootPid !== undefined) {
    signalProcessGroup(rootPid, signal);
  }
  if (token !== undefined) {
    for (const pid of findOwnedProcessIds(token)) {
      signalPid(pid, signal);
    }
  }
}

function canConnect(host: string, port: number): Promise<boolean> {
  return new Promise((resolvePromise) => {
    const socket = createConnection({ host, port });
    const done = (connected: boolean) => {
      socket.removeAllListeners();
      socket.destroy();
      resolvePromise(connected);
    };
    socket.setTimeout(500, () => done(false));
    socket.once("connect", () => done(true));
    socket.once("error", () => done(false));
  });
}

async function isPortListening(port: number): Promise<boolean> {
  const [v4, v6] = await Promise.all([
    canConnect("127.0.0.1", port),
    canConnect("::1", port),
  ]);
  return v4 || v6;
}

async function waitForCleanup(
  rootPid: number | undefined,
  token: string | undefined,
  port: number | undefined,
  timeoutMs: number,
): Promise<boolean> {
  const deadline = Date.now() + timeoutMs;
  while (true) {
    const groupAlive = rootPid !== undefined && isProcessGroupAlive(rootPid);
    if (!groupAlive) {
      const portBusy = port !== undefined && (await isPortListening(port));
      if (!portBusy) {
        const ownedAlive =
          token !== undefined && findOwnedProcessIds(token).length > 0;
        if (!ownedAlive) {
          return true;
        }
      }
    }
    if (Date.now() >= deadline) {
      return false;
    }
    await sleep(50);
  }
}

async function stopOwnedProcesses(
  rootPid: number | undefined,
  token: string | undefined,
  {
    port,
    termTimeoutMs,
    killTimeoutMs,
  }: {
    port?: number;
    termTimeoutMs: number;
    killTimeoutMs: number;
  },
): Promise<boolean> {
  signalOwnedProcesses(rootPid, token, "SIGTERM");
  if (await waitForCleanup(rootPid, token, port, termTimeoutMs)) {
    return true;
  }

  signalOwnedProcesses(rootPid, token, "SIGKILL");
  return await waitForCleanup(rootPid, token, port, killTimeoutMs);
}

async function waitForHostAppReady(
  child: ChildProcess,
  url: string,
  {
    readyTimeoutMs,
    pollIntervalMs,
    requestTimeoutMs,
  }: {
    readyTimeoutMs: number;
    pollIntervalMs: number;
    requestTimeoutMs: number;
  },
): Promise<void> {
  let exitError: Error | null = null;
  let wakeUp: (() => void) | null = null;

  const onExit = (code: number | null, signal: NodeJS.Signals | null) => {
    exitError = new Error(
      `Host app exited before becoming ready (code=${code}, signal=${signal})`,
    );
    wakeUp?.();
  };
  const onError = (error: Error) => {
    exitError = new Error(`Host app failed to start: ${error.message}`);
    wakeUp?.();
  };

  if (child.exitCode !== null || child.signalCode !== null) {
    onExit(child.exitCode, child.signalCode);
  } else {
    child.once("exit", onExit);
    child.once("error", onError);
  }

  const deadline = Date.now() + readyTimeoutMs;
  try {
    while (true) {
      if (exitError) {
        throw exitError;
      }

      const remainingMs = deadline - Date.now();
      if (remainingMs <= 0) {
        throw new Error(
          `Host app did not become ready at ${url} within ${readyTimeoutMs}ms`,
        );
      }

      const controller = new AbortController();
      const fetchTimeout = setTimeout(
        () => controller.abort(),
        Math.min(requestTimeoutMs, remainingMs),
      );
      wakeUp = () => controller.abort();

      try {
        const response = await fetch(url, {
          headers: { Accept: "text/html" },
          signal: controller.signal,
        });
        await response.body?.cancel();
        if (response.ok) {
          if (exitError) {
            throw exitError;
          }
          return;
        }
      } catch {
        // Retry until ready, child exit, or readiness timeout.
      } finally {
        clearTimeout(fetchTimeout);
        wakeUp = null;
      }

      if (exitError) {
        throw exitError;
      }

      const waitMs = Math.min(pollIntervalMs, deadline - Date.now());
      if (waitMs <= 0) {
        throw new Error(
          `Host app did not become ready at ${url} within ${readyTimeoutMs}ms`,
        );
      }

      await new Promise<void>((resolveSleep) => {
        const timer = setTimeout(() => {
          wakeUp = null;
          resolveSleep();
        }, waitMs);
        wakeUp = () => {
          clearTimeout(timer);
          wakeUp = null;
          resolveSleep();
        };
      });
    }
  } finally {
    child.off("exit", onExit);
    child.off("error", onError);
  }
}

async function runTestCommand(
  command: string[],
  cwd: string,
  env: NodeJS.ProcessEnv,
  {
    timeoutMs,
    termTimeoutMs,
    killTimeoutMs,
    onTargetChange,
  }: {
    timeoutMs: number;
    termTimeoutMs: number;
    killTimeoutMs: number;
    onTargetChange: (
      pid: number | undefined,
      token: string | undefined,
    ) => void;
  },
): Promise<TestRunOutcome> {
  const [bin, ...args] = command;
  const token = randomUUID();
  // Spawn detached with a unique env token so the test process and any
  // descendants (including detached workers) can be reaped cleanly.
  const child = spawn(bin, args, {
    cwd,
    env: {
      ...env,
      [PROCESS_TOKEN_ENV]: token,
    },
    detached: true,
    stdio: "inherit",
  });
  onTargetChange(child.pid, token);

  let timedOut = false;
  let timer: ReturnType<typeof setTimeout> | undefined;

  try {
    const exit = await new Promise<Omit<TestRunOutcome, "stoppedCleanly">>(
      (resolvePromise) => {
        let settled = false;
        const finish = (outcome: Omit<TestRunOutcome, "stoppedCleanly">) => {
          if (settled) {
            return;
          }
          settled = true;
          resolvePromise(outcome);
        };

        timer = setTimeout(() => {
          timedOut = true;
          signalOwnedProcesses(child.pid, token, "SIGTERM");
          finish({
            code: null,
            signal: "SIGTERM",
            timedOut: true,
            spawnError: null,
          });
        }, timeoutMs);

        child.once("error", (error) => {
          finish({
            code: null,
            signal: null,
            timedOut: false,
            spawnError: error,
          });
        });
        child.once("exit", (code, signal) => {
          finish({ code, signal, timedOut, spawnError: null });
        });
      },
    );

    const stoppedCleanly = await stopOwnedProcesses(child.pid, token, {
      termTimeoutMs,
      killTimeoutMs,
    });
    return { ...exit, stoppedCleanly };
  } finally {
    if (timer !== undefined) {
      clearTimeout(timer);
    }
    onTargetChange(undefined, undefined);
  }
}

function isQuarantineFailureRecord(value: unknown): boolean {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const testName = "test_name" in value ? value.test_name : undefined;
  const testPath = "test_path" in value ? value.test_path : undefined;
  const filePath = "file_path" in value ? value.file_path : undefined;
  return (
    typeof testName === "string" &&
    testName.length > 0 &&
    (testPath === null ||
      testPath === undefined ||
      typeof testPath === "string") &&
    (filePath === null ||
      filePath === undefined ||
      typeof filePath === "string")
  );
}

function readQuarantineRecords(filePath: string): {
  validLines: string[];
  invalidCount: number;
} {
  if (!existsSync(filePath)) {
    return { validLines: [], invalidCount: 0 };
  }
  const validLines: string[] = [];
  let invalidCount = 0;
  for (const line of readFileSync(filePath, "utf8").split("\n")) {
    const trimmed = line.trim();
    if (!trimmed) {
      continue;
    }
    try {
      const parsed: unknown = JSON.parse(trimmed);
      if (isQuarantineFailureRecord(parsed)) {
        validLines.push(trimmed);
      } else {
        invalidCount += 1;
      }
    } catch {
      invalidCount += 1;
    }
  }
  return { validLines, invalidCount };
}

function isCypressFinishedResult(
  value: unknown,
): value is CypressFinishedResult {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const status = "status" in value ? value.status : undefined;
  const totalFailed = "totalFailed" in value ? value.totalFailed : undefined;
  const totalTests = "totalTests" in value ? value.totalTests : undefined;
  return (
    status === "finished" &&
    typeof totalFailed === "number" &&
    Number.isSafeInteger(totalFailed) &&
    totalFailed >= 0 &&
    typeof totalTests === "number" &&
    Number.isSafeInteger(totalTests) &&
    totalTests >= 0
  );
}

function readCypressResult(filePath: string): CypressFinishedResult | null {
  if (!existsSync(filePath)) {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(readFileSync(filePath, "utf8"));
    return isCypressFinishedResult(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function isNormalizedTest(value: unknown): value is NormalizedTest {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const name = "name" in value ? value.name : undefined;
  const status = "status" in value ? value.status : undefined;
  const file = "file" in value ? value.file : undefined;
  const path = "path" in value ? value.path : undefined;
  return (
    typeof name === "string" &&
    (status === "failure" || status === "flake" || status === "passed") &&
    (file === undefined || file === null || typeof file === "string") &&
    (path === undefined || path === null || typeof path === "string")
  );
}

function readDeferredOutcomes(filePath: string): {
  entries: NormalizedTest[];
  corrupt: boolean;
} {
  if (!existsSync(filePath)) {
    return { entries: [], corrupt: false };
  }
  const entries: NormalizedTest[] = [];
  let corrupt = false;
  for (const line of readFileSync(filePath, "utf8").split("\n")) {
    const trimmed = line.trim();
    if (!trimmed) {
      continue;
    }
    try {
      const parsed: unknown = JSON.parse(trimmed);
      if (isNormalizedTest(parsed)) {
        entries.push(parsed);
      } else {
        console.error(`[ci-conductor] invalid deferred outcome: ${trimmed}`);
        corrupt = true;
      }
    } catch {
      console.error(`[ci-conductor] unparseable deferred outcome: ${trimmed}`);
      corrupt = true;
    }
  }
  return { entries, corrupt };
}

function testIdentityKey(
  test: Pick<NormalizedTest, "file" | "path" | "name">,
): string {
  return JSON.stringify([test.file ?? null, test.path ?? null, test.name]);
}

function selectRecoveredPasses(
  perComboEntries: NormalizedTest[][],
  expectedCount: number,
): NormalizedTest[] {
  if (expectedCount === 0 || perComboEntries.length !== expectedCount) {
    return [];
  }

  const passedByCombo: Array<Set<string>> = [];
  const nonPassedByCombo: Array<Set<string>> = [];
  const candidates = new Map<string, NormalizedTest>();

  for (const entries of perComboEntries) {
    const passed = new Set<string>();
    const nonPassed = new Set<string>();
    for (const entry of entries) {
      const key = testIdentityKey(entry);
      if (entry.status === "passed") {
        passed.add(key);
        if (!candidates.has(key)) {
          candidates.set(key, entry);
        }
      } else {
        nonPassed.add(key);
      }
    }
    passedByCombo.push(passed);
    nonPassedByCombo.push(nonPassed);
  }

  const recovered: NormalizedTest[] = [];
  for (const [key, test] of candidates) {
    const passedEverywhere = passedByCombo.every(
      (passed, i) => passed.has(key) && !nonPassedByCombo[i].has(key),
    );
    if (passedEverywhere) {
      recovered.push(test);
    }
  }

  return recovered;
}

function stageFailureArtifacts(
  cypressDir: string,
  artifactsDir: string,
  fallbackArtifactsDir: string,
  artifactName: string,
  label: string,
): { staged: boolean; preservedOnDisk: boolean } {
  try {
    mkdirSync(artifactsDir, { recursive: true });
    renameSync(cypressDir, join(artifactsDir, artifactName));
    return { staged: true, preservedOnDisk: true };
  } catch (primaryError) {
    console.error(
      `::error::Failed to stage Cypress artifacts for ${label}: ${String(primaryError)}`,
    );
  }

  // Move recordings to a separate uploadable fallback directory so the next
  // combination's cleanup of `./cypress` does not destroy the evidence.
  const fallbackDest = join(fallbackArtifactsDir, artifactName);
  try {
    mkdirSync(fallbackArtifactsDir, { recursive: true });
    try {
      renameSync(cypressDir, fallbackDest);
    } catch {
      cpSync(cypressDir, fallbackDest, { recursive: true });
      rmSync(cypressDir, { recursive: true, force: true });
    }
    return { staged: false, preservedOnDisk: true };
  } catch (fallbackError) {
    console.error(
      `::error::Failed to preserve fallback Cypress artifacts for ${label}: ${String(fallbackError)}`,
    );
    return { staged: false, preservedOnDisk: false };
  }
}

type CombinationRunResult = {
  failedRuns: string[];
  incomplete: boolean;
  abortLoop: boolean;
  quarantineLines: string[];
  deferredEntries?: NormalizedTest[];
  deferPassesCorrupt: boolean;
};

async function runSingleCombination(
  combo: HostAppCombination,
  index: number,
  context: {
    workspaceDir: string;
    cypressDir: string;
    artifactsDir: string;
    fallbackArtifactsDir: string;
    runTempDir: string;
    shouldDeferPasses: boolean;
    ciConductorActive: boolean;
    readyTimeoutMs: number;
    testTimeoutMs: number;
    runDeadline: number;
    pollIntervalMs: number;
    termTimeoutMs: number;
    killTimeoutMs: number;
    requestTimeoutMs: number;
    isShuttingDown: () => boolean;
    onHostChange: (
      pid: number | undefined,
      token: string | undefined,
      port: number | undefined,
    ) => void;
    onTestChange: (pid: number | undefined, token: string | undefined) => void;
  },
): Promise<CombinationRunResult> {
  const label = `${combo.suite} (${combo.environment})`;
  const failedRuns: string[] = [];
  const quarantineLines: string[] = [];
  let incomplete = false;
  let abortLoop = false;
  let deferredEntries: NormalizedTest[] | undefined;
  let deferPassesCorrupt = false;

  console.log(`::group::${label}`);
  try {
    if (await isPortListening(combo.port)) {
      console.error(
        `::error::Port ${combo.port} is already in use before starting ${label}`,
      );
      failedRuns.push(`${label}: port ${combo.port} busy`);
      return {
        failedRuns,
        incomplete: true,
        abortLoop: true,
        quarantineLines,
        deferPassesCorrupt,
      };
    }

    const hostToken = randomUUID();
    const child = spawn(combo.appRunCommand, {
      shell: true,
      detached: true,
      stdio: "inherit",
      cwd: combo.appCwd,
      env: {
        ...combo.appEnv,
        [PROCESS_TOKEN_ENV]: hostToken,
      },
    });
    context.onHostChange(child.pid, hostToken, combo.port);

    // Keep observing host exit until intentional teardown begins so a host
    // crash during Cypress cannot be mistaken for clean teardown.
    let intentionalTeardown = false;
    const hostExitState: {
      unexpected: {
        code: number | null;
        signal: NodeJS.Signals | null;
      } | null;
    } = { unexpected: null };
    const onHostExit = (code: number | null, signal: NodeJS.Signals | null) => {
      if (!intentionalTeardown) {
        hostExitState.unexpected = { code, signal };
      }
    };
    child.once("exit", onHostExit);

    try {
      let ready = false;
      try {
        await waitForHostAppReady(child, `http://localhost:${combo.port}`, {
          readyTimeoutMs: context.readyTimeoutMs,
          pollIntervalMs: context.pollIntervalMs,
          requestTimeoutMs: context.requestTimeoutMs,
        });
        ready = true;
      } catch (error) {
        console.error(
          `::error::Failed to launch ${label}: ${error instanceof Error ? error.message : String(error)}`,
        );
        failedRuns.push(`${label}: launch failed`);
        incomplete = true;
      }

      if (ready && !context.isShuttingDown()) {
        let clearedCypress = false;
        try {
          rmSync(context.cypressDir, { recursive: true, force: true });
          clearedCypress = true;
        } catch (error) {
          console.error(
            `::error::Failed to clear ${context.cypressDir} before ${label}: ${String(error)}`,
          );
          failedRuns.push(`${label}: cypress dir cleanup failed`);
          incomplete = true;
          abortLoop = true;
        }

        if (clearedCypress) {
          // Give each combination its own quarantine file so a later
          // combination cannot truncate or erase earlier recorded failures.
          const comboQuarantineFile = join(
            context.runTempDir,
            `quarantine-${index}.jsonl`,
          );
          const resultFile = join(context.runTempDir, `result-${index}.json`);
          const deferFile = context.shouldDeferPasses
            ? join(context.runTempDir, `passes-${index}.jsonl`)
            : undefined;
          const testEnv: NodeJS.ProcessEnv = {
            ...process.env,
            QUARANTINE_FAILURES_FILE: comboQuarantineFile,
            CYPRESS_RESULT_FILE: resultFile,
            ...combo.testEnv,
          };
          if (deferFile) {
            testEnv.CI_CONDUCTOR_DEFER_PASSES_FILE = deferFile;
          } else {
            delete testEnv.CI_CONDUCTOR_DEFER_PASSES_FILE;
          }

          const testOutcome = await runTestCommand(
            combo.testCommand,
            context.workspaceDir,
            testEnv,
            {
              timeoutMs: Math.min(
                context.testTimeoutMs,
                Math.max(1, context.runDeadline - Date.now()),
              ),
              termTimeoutMs: context.termTimeoutMs,
              killTimeoutMs: context.killTimeoutMs,
              onTargetChange: context.onTestChange,
            },
          );

          // Verify the HTTP listener itself is still accepting connections
          // before starting teardown so a live launcher cannot mask a dead
          // worker process.
          const hostListenerAlive =
            hostExitState.unexpected === null &&
            !context.isShuttingDown() &&
            (await isPortListening(combo.port));

          if (testOutcome.spawnError) {
            console.error(
              `::error::Failed to run tests for ${label}: ${testOutcome.spawnError.message}`,
            );
          }
          if (testOutcome.timedOut) {
            console.error(
              `::error::Tests for ${label} timed out after ${context.testTimeoutMs}ms`,
            );
          }
          if (!testOutcome.stoppedCleanly) {
            console.error(
              `::error::Test process tree for ${label} did not stop cleanly`,
            );
            incomplete = true;
            abortLoop = true;
          }
          if (hostExitState.unexpected !== null && !context.isShuttingDown()) {
            console.error(
              `::error::Host app for ${label} exited unexpectedly during tests (code=${hostExitState.unexpected.code}, signal=${hostExitState.unexpected.signal})`,
            );
            incomplete = true;
          } else if (!hostListenerAlive && !context.isShuttingDown()) {
            console.error(
              `::error::Host app for ${label} stopped listening on port ${combo.port} during tests`,
            );
            incomplete = true;
          }

          const testFailed =
            testOutcome.spawnError !== null ||
            testOutcome.timedOut ||
            testOutcome.code !== 0 ||
            testOutcome.signal !== null;
          const cypressResult = readCypressResult(resultFile);
          const comboQuarantine = readQuarantineRecords(comboQuarantineFile);
          quarantineLines.push(...comboQuarantine.validLines);

          // Require a completed Cypress result, intact quarantine records, and
          // a live host listener throughout the run before allowing quarantine
          // or deferred pass reporting.
          const completedCleanly =
            !testOutcome.timedOut &&
            testOutcome.spawnError === null &&
            testOutcome.signal === null &&
            hostExitState.unexpected === null &&
            hostListenerAlive &&
            comboQuarantine.invalidCount === 0 &&
            cypressResult !== null &&
            (testFailed
              ? cypressResult.totalFailed > 0 &&
                comboQuarantine.validLines.length >= cypressResult.totalFailed
              : cypressResult.totalFailed === 0 &&
                cypressResult.totalTests > 0);

          if (!completedCleanly) {
            incomplete = true;
          }

          if (testFailed || !completedCleanly) {
            const failureLabel = testOutcome.timedOut
              ? `${label}: timed out`
              : hostExitState.unexpected !== null
                ? `${label}: host exited unexpectedly`
                : !hostListenerAlive && !context.isShuttingDown()
                  ? `${label}: host stopped listening`
                  : label;
            failedRuns.push(failureLabel);
            if (existsSync(context.cypressDir)) {
              const artifactStatus = stageFailureArtifacts(
                context.cypressDir,
                context.artifactsDir,
                context.fallbackArtifactsDir,
                `${combo.suite}-${combo.environment}`,
                label,
              );
              if (!artifactStatus.staged) {
                incomplete = true;
              }
              if (!artifactStatus.preservedOnDisk) {
                abortLoop = true;
              }
            }
          }

          if (deferFile) {
            const outcome = readDeferredOutcomes(deferFile);
            deferredEntries = outcome.entries;
            if (outcome.corrupt) {
              deferPassesCorrupt = true;
            }
            if (context.ciConductorActive) {
              if (outcome.entries.length === 0) {
                deferPassesCorrupt = true;
              }
              if (
                testFailed &&
                !outcome.entries.some((entry) => entry.status !== "passed")
              ) {
                deferPassesCorrupt = true;
              }
            }
          }
        }
      }
    } finally {
      intentionalTeardown = true;
      child.off("exit", onHostExit);
      const stopped = await stopOwnedProcesses(child.pid, hostToken, {
        port: combo.port,
        termTimeoutMs: context.termTimeoutMs,
        killTimeoutMs: context.killTimeoutMs,
      });
      context.onHostChange(undefined, undefined, undefined);
      if (!stopped) {
        console.error(
          `::error::Host app for ${label} did not stop cleanly on port ${combo.port}`,
        );
        failedRuns.push(`${label}: stop failed`);
        incomplete = true;
        abortLoop = true;
      }
    }
  } finally {
    console.log("::endgroup::");
  }

  return {
    failedRuns,
    incomplete,
    abortLoop,
    quarantineLines,
    deferredEntries,
    deferPassesCorrupt,
  };
}

async function reportDeferredPasses(
  recoveredPasses: NormalizedTest[],
  {
    attempt,
    ciConductorTestSuite,
    ciConductorDryRun,
  }: {
    attempt: number;
    ciConductorTestSuite: string;
    ciConductorDryRun: boolean;
  },
): Promise<void> {
  if (recoveredPasses.length === 0) {
    return;
  }
  if (ciConductorDryRun) {
    console.log(
      `[ci-conductor] (dry run) would POST ${recoveredPasses.length} deferred pass(es):`,
      JSON.stringify({
        repo_id: toNumber(
          process.env.REPO_ID ?? process.env.GITHUB_REPOSITORY_ID,
        ),
        run_id: toNumber(process.env.GITHUB_RUN_ID),
        attempt,
        job_id: toNumber(process.env.JOB_ID),
        test_suite: ciConductorTestSuite,
        sha: process.env.COMMIT_SHA || process.env.GITHUB_SHA || null,
        target_branch:
          process.env.TARGET_BRANCH || process.env.GITHUB_BASE_REF || null,
        tests: recoveredPasses,
      }),
    );
    return;
  }
  await reportTestFailures(recoveredPasses, ciConductorTestSuite);
}

export async function runSdkHostApps(
  options: RunSdkHostAppsOptions,
): Promise<RunSdkHostAppsResult> {
  const {
    combinations,
    workspaceDir,
    quarantineFailuresFile,
    githubOutputPath,
    attempt,
    ciConductorTestSuite,
    ciConductorDryRun,
    readyTimeoutMs = DEFAULT_READY_TIMEOUT_MS,
    testTimeoutMs = DEFAULT_TEST_TIMEOUT_MS,
    totalBudgetMs = DEFAULT_TOTAL_BUDGET_MS,
    pollIntervalMs = DEFAULT_POLL_INTERVAL_MS,
    termTimeoutMs = DEFAULT_TERM_TIMEOUT_MS,
    killTimeoutMs = DEFAULT_KILL_TIMEOUT_MS,
    requestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
  } = options;

  const cypressDir = join(workspaceDir, "cypress");
  const artifactsDir = join(workspaceDir, "cypress-artifacts");
  const fallbackArtifactsDir = join(workspaceDir, "cypress-artifacts-fallback");
  rmSync(artifactsDir, { recursive: true, force: true });
  rmSync(fallbackArtifactsDir, { recursive: true, force: true });
  rmSync(quarantineFailuresFile, { force: true });

  // Defer passes on every rerun (including single-combination groups like
  // data-app) so a mid-spec crash cannot report recoveries before completion.
  const shouldDeferPasses = attempt > 1;
  const ciConductorActive =
    Boolean(process.env.CI_CONDUCTOR_BASE_URL) || ciConductorDryRun;
  const runTempDir = mkdtempSync(join(tmpdir(), "sdk-host-apps-"));
  const runDeadline = Date.now() + totalBudgetMs;

  const failedRuns: string[] = [];
  const verifiedQuarantineLines: string[] = [];
  const perComboEntries: NormalizedTest[][] = [];
  let incomplete = false;
  let deferPassesCorrupt = false;
  let shuttingDown = false;
  let shutdownPromise: Promise<never> | null = null;
  let activeHostPid: number | undefined;
  let activeHostToken: string | undefined;
  let activeTestPid: number | undefined;
  let activeTestToken: string | undefined;
  let activePort: number | undefined;

  const cleanupOnSignal = (signal: NodeJS.Signals) => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    // Capture current targets before the main loop's finally blocks clear them.
    const testPid = activeTestPid;
    const testToken = activeTestToken;
    const hostPid = activeHostPid;
    const hostToken = activeHostToken;
    const port = activePort;
    shutdownPromise = (async (): Promise<never> => {
      signalOwnedProcesses(testPid, testToken, "SIGKILL");
      signalOwnedProcesses(hostPid, hostToken, "SIGKILL");
      const deadline = Date.now() + SIGNAL_SHUTDOWN_TIMEOUT_MS;
      while (Date.now() < deadline) {
        const testAlive =
          (testPid !== undefined && isProcessGroupAlive(testPid)) ||
          (testToken !== undefined &&
            findOwnedProcessIds(testToken).length > 0);
        const hostAlive =
          (hostPid !== undefined && isProcessGroupAlive(hostPid)) ||
          (hostToken !== undefined &&
            findOwnedProcessIds(hostToken).length > 0);
        const portBusy = port !== undefined && (await isPortListening(port));
        if (!testAlive && !hostAlive && !portBusy) {
          break;
        }
        await sleep(50);
      }
      rmSync(runTempDir, { recursive: true, force: true });
      process.exit(signal === "SIGINT" ? 130 : 143);
    })();
  };
  process.on("SIGINT", cleanupOnSignal);
  process.on("SIGTERM", cleanupOnSignal);

  try {
    for (let i = 0; i < combinations.length; i++) {
      if (shuttingDown) {
        break;
      }

      const remainingBudgetMs = runDeadline - Date.now();
      if (remainingBudgetMs <= 0) {
        console.error(
          `::error::Stopping before ${combinations[i].suite} (${combinations[i].environment}) to stay within ${totalBudgetMs}ms budget`,
        );
        failedRuns.push("time budget exceeded");
        incomplete = true;
        break;
      }

      const comboResult = await runSingleCombination(combinations[i], i, {
        workspaceDir,
        cypressDir,
        artifactsDir,
        fallbackArtifactsDir,
        runTempDir,
        shouldDeferPasses,
        ciConductorActive,
        readyTimeoutMs: Math.min(readyTimeoutMs, remainingBudgetMs),
        testTimeoutMs: Math.min(testTimeoutMs, remainingBudgetMs),
        runDeadline,
        pollIntervalMs,
        termTimeoutMs,
        killTimeoutMs,
        requestTimeoutMs,
        isShuttingDown: () => shuttingDown,
        onHostChange: (pid, token, port) => {
          activeHostPid = pid;
          activeHostToken = token;
          activePort = port;
        },
        onTestChange: (pid, token) => {
          activeTestPid = pid;
          activeTestToken = token;
        },
      });

      failedRuns.push(...comboResult.failedRuns);
      verifiedQuarantineLines.push(...comboResult.quarantineLines);
      if (comboResult.incomplete) {
        incomplete = true;
      }
      if (comboResult.deferredEntries) {
        perComboEntries.push(comboResult.deferredEntries);
      }
      if (comboResult.deferPassesCorrupt) {
        deferPassesCorrupt = true;
      }
      if (comboResult.abortLoop || shuttingDown) {
        break;
      }
    }

    if (shutdownPromise) {
      return await shutdownPromise;
    }

    if (verifiedQuarantineLines.length > 0) {
      mkdirSync(dirname(quarantineFailuresFile), { recursive: true });
      writeFileSync(
        quarantineFailuresFile,
        `${verifiedQuarantineLines.join("\n")}\n`,
      );
    }

    const recoveredPasses =
      shouldDeferPasses && !incomplete && !deferPassesCorrupt
        ? selectRecoveredPasses(perComboEntries, combinations.length)
        : [];
    await reportDeferredPasses(recoveredPasses, {
      attempt,
      ciConductorTestSuite,
      ciConductorDryRun,
    });

    if (githubOutputPath) {
      appendFileSync(
        githubOutputPath,
        `incomplete=${incomplete ? "true" : "false"}\n`,
      );
    }

    return { failedRuns, incomplete, recoveredPasses };
  } finally {
    process.off("SIGINT", cleanupOnSignal);
    process.off("SIGTERM", cleanupOnSignal);
    rmSync(runTempDir, { recursive: true, force: true });
  }
}

function parseList(raw: string | undefined, name: string): string[] {
  const items = (raw ?? "")
    .split(/\s+/)
    .map((item) => item.trim())
    .filter(Boolean);
  if (items.length === 0) {
    throw new Error(`${name} is required`);
  }
  return items;
}

export function buildCombinationsFromEnv(
  workspaceDir: string,
  env: NodeJS.ProcessEnv = process.env,
): HostAppCombination[] {
  const suites = parseList(env.HOST_APP_SUITES, "HOST_APP_SUITES");
  const environments = parseList(
    env.HOST_APP_ENVIRONMENTS,
    "HOST_APP_ENVIRONMENTS",
  );

  for (const environment of environments) {
    if (!VALID_ENVIRONMENTS.has(environment)) {
      throw new Error(`Invalid HOST_APP_ENVIRONMENTS value: ${environment}`);
    }
  }

  const setupConfigsBySuite = new Map(Object.entries(HOST_APP_SETUP_CONFIGS));
  const combinations: HostAppCombination[] = [];
  for (const suite of suites) {
    const setupConfig = setupConfigsBySuite.get(suite);
    if (!setupConfig) {
      throw new Error(`Unknown host app suite: ${suite}`);
    }

    for (const environment of environments) {
      // Keep the same secret-isolated env as e2e/runner/cypress-runner-utils.js
      // so host-app npm scripts never inherit CI tokens or webhook secrets.
      const appEnv: Record<string, string> = {};
      if (env.PATH !== undefined) {
        appEnv.PATH = env.PATH;
      }
      for (const [key, value] of Object.entries(setupConfig.env)) {
        appEnv[key] = String(value);
      }
      appEnv.WATCH = environment === "development" ? "true" : "false";
      appEnv.HOST_APP_ENVIRONMENT = environment;

      combinations.push({
        suite,
        environment,
        appRunCommand: setupConfig["app-run-command"],
        appCwd: resolve(
          workspaceDir,
          "e2e/embedding-sdk-host-apps",
          setupConfig.appName,
        ),
        appEnv,
        port: Number(setupConfig.env.CLIENT_PORT),
        testCommand: ["node", "e2e/runner/run_cypress_ci.js", suite],
        testEnv: { HOST_APP_ENVIRONMENT: environment },
      });
    }
  }

  return combinations;
}

async function main(): Promise<void> {
  const workspaceDir = process.cwd();
  const combinations = buildCombinationsFromEnv(workspaceDir);
  const ciConductorDryRun = process.env.CI_CONDUCTOR_DRY_RUN === "true";

  const result = await runSdkHostApps({
    combinations,
    workspaceDir,
    quarantineFailuresFile:
      process.env.QUARANTINE_FAILURES_FILE ??
      resolve(workspaceDir, "target/quarantine-failures.jsonl"),
    githubOutputPath: process.env.GITHUB_OUTPUT,
    attempt: toNumber(process.env.GITHUB_RUN_ATTEMPT) ?? 1,
    ciConductorTestSuite: process.env.CI_CONDUCTOR_TEST_SUITE || "e2e",
    ciConductorDryRun,
  });

  if (result.failedRuns.length > 0 || result.incomplete) {
    if (result.failedRuns.length > 0) {
      console.error("Failed host app runs:");
      for (const run of result.failedRuns) {
        console.error(`  - ${run}`);
      }
    }
    process.exit(1);
  }
}

if (require.main === module) {
  main().catch((error: unknown) => {
    console.error(error);
    process.exit(1);
  });
}
