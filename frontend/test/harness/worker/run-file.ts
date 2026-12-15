// Runs one spec file: collects its tests, runs them as node:test subtests in
// jest's order with jest's hooks, and then resets the worker for the next file.
import { createRequire } from "node:module";
import path from "node:path";
import type { TestContext } from "node:test";
import { setImmediate as realSetImmediate } from "node:timers";

import { root, testTimeoutMs } from "../jest-config.ts";
import type { TestIdentity } from "../types.ts";

import {
  runInFileScope,
  runInTestScope,
  takeLateLeaks,
  takeRunningWorkOf,
  trackAsyncWrapper,
} from "./async-leaks.ts";
import {
  type Hooks,
  type Suite,
  type TestFunction,
  type TestNode,
  collect,
  createSuite,
  forgetPackageHooks,
  fullName,
  hookTimeoutOf,
  invokeTestFunction,
  packageHooks,
  rootSuite,
  selectTests,
  setRunningTest,
} from "./collect.ts";
import { environmentOptionsOf } from "./docblock.ts";
import { currentWindow, replaceWindow } from "./dom.ts";
import {
  clearCallHistory,
  dropUnmatchedCalls,
  flushAndRemoveRoutes,
  removeRoutes,
  setTestPhase,
} from "./fetch-mock.ts";
import { logFile } from "./file-log.ts";
import {
  finishSnapshots,
  forgetTestTimeoutOfFile,
  moduleMocker,
  resetAssertions,
  setCurrentTestName,
  startSnapshots,
  takeAssertionErrors,
  testTimeoutOfFile,
} from "./jest-object.ts";
import { recordSetupMocks, resetMocksForNextFile } from "./mocks.ts";
import { evictModules, evictProjectModules } from "./module-cache.ts";
import {
  WINDOW_BOUND_PACKAGES,
  mirrorGlobalsAgain,
  restoreSharedPackages,
} from "./package-loading.ts";
import { globals, tryTo } from "./properties.ts";
import { inspectReact } from "./react-state.ts";
import {
  recordRealmBaseline,
  restoreEnvironment,
  restoreRealm,
} from "./realm.ts";
import {
  describeError,
  namesOfTestsWithoutPass,
  recordFailure,
  recordLateFailure,
  recordPassed,
  recordSkipped,
  recordSuiteError,
  recordTodo,
  startTestOutput,
  takeTestOutput,
} from "./results.ts";
import { restoreSetupMocks, runSetupFiles } from "./setup-files.ts";
import {
  rememberCanvasMocks,
  resetClipboard,
  resetFocus,
  restoreCanvasMocks,
} from "./shared-packages.ts";
import {
  TestTimeoutError,
  clearPendingTimers,
  fakeClock,
  isPoisoned,
  poisonWorker,
  realSystemTime,
  restoreTimerGlobals,
  trackTimers,
  withDeadline,
} from "./timers.ts";

type HookChain = Pick<Hooks, "beforeEach" | "afterEach">;
type Failure = { error: unknown };

// jest gives each hook and each test body its own deadline: the one that the
// hook or the test sets, or else the file's jest.setTimeout, or else
// testTimeout.
const TEST_TIMEOUT_MS = Number(process.env.NT_TIMEOUT ?? testTimeoutMs ?? 5000);
const HOOK_TIMEOUT_MS = process.env.NT_HOOK_TIMEOUT
  ? Number(process.env.NT_HOOK_TIMEOUT)
  : undefined;

const defaultTestTimeoutMs = () => testTimeoutOfFile() ?? TEST_TIMEOUT_MS;

// fetch-mock cancels an aborted request's body from an AbortSignal handler,
// and undici has already locked that stream, so the error arrives
// asynchronously. jest's jsdom reports it to the console.
const FETCH_MOCK_ABORT_RACE = /locked for exclusive reading/;

const require = createRequire(import.meta.url);

let repositoryReset: () => void = () => {};
let pendingUncaught: Failure | null = null;
// React Testing Library switches React's act environment flag on for a file,
// then off and back on around each waitFor. An async act that a waitFor did
// not wait for restores the "off" it saw when it started, whenever it
// completes. When that lands after the waitFor has returned, the flag stays
// off for the rest of the file. So each test starts with the value the file
// was given.
let actEnvironmentForFile: unknown;

export function setRepositoryReset(reset: () => void): void {
  repositoryReset = reset;
}

/**
 * node:test fails the running test on an uncaught exception and moves on
 * while the runner is still cleaning it up, so the cleanup would land inside
 * later tests. The error is kept instead. As in jest, it fails the test that
 * is running, or else the file.
 */
export function captureUncaughtExceptions(): void {
  process.setUncaughtExceptionCaptureCallback(captureError);
}

// node:test adds its own listener for unhandled rejections when its first
// test starts, and that listener aborts the running test in the same way.
function captureUnhandledRejections(): void {
  for (const listener of process.listeners("unhandledRejection")) {
    if (listener !== captureError) {
      process.off("unhandledRejection", listener);
    }
  }
  if (!process.listeners("unhandledRejection").includes(captureError)) {
    process.on("unhandledRejection", captureError);
  }
}

function captureError(error: unknown): void {
  if (FETCH_MOCK_ABORT_RACE.test(describeError(error).message)) {
    return;
  }
  pendingUncaught ??= { error };
}

// Node reports a rejection that nothing handles only once the current
// macrotask ends. A test that rejects a promise and then waits gets its
// failure during the wait. One that does not wait gets it at the end of its
// file, after the reset has cleared the file's timers, so that nothing of the
// file runs during this turn of the event loop.
function waitForUnhandledRejections(): Promise<void> {
  return new Promise((resolve) => realSetImmediate(resolve));
}

// An error that no test was running for fails the file, as in jest.
function recordPendingErrorOnFile(): void {
  if (pendingUncaught) {
    recordSuiteError("an uncaught error", pendingUncaught.error);
    pendingUncaught = null;
  }
}

let previousFile: string | null = null;

export function runFile(t: TestContext, file: string): Promise<void> {
  return runInFileScope(file, () => runFileInScope(t, file));
}

async function runFileInScope(t: TestContext, file: string): Promise<void> {
  const startedAt = Date.now();
  const environmentOptions = environmentOptionsOf(file);
  // The window for the next file has the project's options, so a file with
  // options of its own gets a window of its own.
  if (Object.keys(environmentOptions).length > 0) {
    replaceWindowForNextFile(environmentOptions);
  }
  captureUnhandledRejections();
  forgetTestTimeoutOfFile();
  recordSetupMocks();
  startSnapshots(file);
  evictProjectModules();
  runSetupFiles();
  trackAsyncWrapper();

  // The scheduler of an earlier file runs on real timers, so a root that its
  // cleanup did not unmount can still render after the last check of that file.
  checkReactForFile(
    previousFile
      ? `An earlier file in this worker, ${path.relative(root, previousFile)},`
      : "Code that ran before this file",
    `The tests of this file are skipped. ${NEXT_FILE_IN_NEW_WORKER}`,
  );
  const fileSuite = createSuite(file, "run");
  try {
    collect(fileSuite, () => require(file));
  } catch (error) {
    // The reset between files does not run for a file that did not load, so
    // the next file needs a new worker, also if React is stuck.
    poisonWorker();
    throw error;
  }
  checkReactForFile(
    "Loading the file",
    `The tests of the file are skipped. ${NEXT_FILE_IN_NEW_WORKER}`,
  );
  const isStuckBeforeTests = isPoisoned();
  selectTests(fileSuite);
  try {
    if (isStuckBeforeTests) {
      recordNotRun(fileSuite);
    } else {
      await runFileSuite(t, fileSuite);
    }
  } finally {
    logFile(path.relative(root, file), startedAt);
    await resetForNextFile();
    recordLateLeaks();
    await waitForUnhandledRejections();
    recordPendingErrorOnFile();
    // The reset gives the file's code more turns to render.
    checkReactForFile("The file", NEXT_FILE_IN_NEW_WORKER);
    previousFile = file;
  }
}

async function runFileSuite(t: TestContext, fileSuite: Suite): Promise<void> {
  const setupError = await runBeforeAll([
    ...packageHooks.beforeAll,
    ...rootSuite.beforeAll,
  ]);
  actEnvironmentForFile = globals.IS_REACT_ACT_ENVIRONMENT;
  try {
    if (setupError) {
      failTestsIn(fileSuite, setupError);
    } else if (fileSuite.mode === "skip") {
      recordNotRun(fileSuite);
    } else {
      await runSuite(t, fileSuite, {
        isFileLevel: true,
        beforeEach: [...packageHooks.beforeEach, ...rootSuite.beforeEach],
        afterEach: [...packageHooks.afterEach, ...rootSuite.afterEach],
      });
    }
  } finally {
    await runAfterAll([...rootSuite.afterAll, ...packageHooks.afterAll]);
  }
}

// jest runs every beforeAll hook of a block, and a failure in one fails each
// test in the block.
async function runBeforeAll(hooks: TestFunction[]): Promise<Failure | null> {
  let failure: Failure | null = null;
  for (const fn of hooks) {
    try {
      await runHook(fn);
    } catch (error) {
      failure ??= { error };
    }
  }
  recordPendingErrorOnFile();
  // With no hook, the next check finds the state and names its culprit.
  const stuck =
    hooks.length > 0
      ? checkReact(
          "A beforeAll hook",
          `The tests of its block fail. ${REST_SKIPPED}`,
        )
      : null;
  return failure ?? stuck;
}

// jest reports the error of an afterAll hook on the file, whose tests keep
// their results.
async function runAfterAll(hooks: TestFunction[]): Promise<void> {
  let hasFailed = false;
  for (const fn of hooks) {
    try {
      await runHook(fn);
    } catch (error) {
      hasFailed = true;
      recordSuiteError("afterAll", error);
    }
  }
  recordPendingErrorOnFile();
  const stuck =
    hooks.length > 0 ? checkReact("An afterAll hook", REST_SKIPPED) : null;
  if (stuck && !hasFailed) {
    recordSuiteError("afterAll", stuck.error);
  }
}

// React stays loaded in the worker, so a later file could not render. The
// error goes to the culprit, where jest's own runner would fail the next test
// of the file that renders.
const NEXT_FILE_IN_NEW_WORKER = "A new worker runs the next file.";
const REST_SKIPPED = `The later tests of its file are skipped. ${NEXT_FILE_IN_NEW_WORKER}`;

function checkReactForFile(culprit: string, consequence: string): void {
  const failure = checkReact(culprit, consequence);
  if (failure) {
    recordSuiteError("the file", failure.error);
  }
}

// The failure of the culprit: React left inside a commit, or else an error
// that work the culprit left pending threw when the check ran it.
function checkReact(culprit: string, consequence: string): Failure | null {
  if (isPoisoned()) {
    return null;
  }
  const { isStuck, pendingWorkFailure } = inspectReact();
  if (!isStuck) {
    return pendingWorkFailure;
  }
  poisonWorker();
  const message = `${culprit} left React inside a commit. ${consequence}`;
  process.stderr.write(`[harness] ${message}\n`);
  return {
    error: new Error(message, { cause: pendingWorkFailure?.error }),
  };
}

function runHook(fn: TestFunction): Promise<unknown> {
  const timeoutMs =
    hookTimeoutOf(fn) ?? HOOK_TIMEOUT_MS ?? defaultTestTimeoutMs();
  return withDeadline(() => invokeTestFunction(fn, "hook"), timeoutMs, "hook");
}

// The tests of a block that has none to run. A todo test stays a todo.
function recordNotRun(suite: Suite): void {
  for (const child of suite.children) {
    if (child.type === "suite") {
      recordNotRun(child.suite);
      continue;
    }
    const identity = { ancestors: child.path, title: child.name };
    if (child.mode === "todo") {
      recordTodo([identity]);
    } else {
      recordSkipped([identity]);
    }
  }
}

// The tests of a block whose beforeAll failed. They fail with its error and do
// not run. Skipped and todo tests keep their state.
function failTestsIn(suite: Suite, { error }: Failure): void {
  for (const child of suite.children) {
    if (child.type === "suite") {
      failTestsIn(child.suite, { error });
      continue;
    }
    const identity = { ancestors: child.path, title: child.name };
    if (child.mode === "todo") {
      recordTodo([identity]);
    } else if (child.mode === "skip") {
      recordSkipped([identity]);
    } else {
      recordFailure(fullName(child, " > "), error, "", identity);
    }
  }
}

async function runSuite(
  t: TestContext,
  suite: Suite,
  outer: HookChain & { isFileLevel: boolean },
): Promise<void> {
  // A hook at the top level of a spec file is in jest's root block, together
  // with the setup files' hooks and after them. Only hooks inside a describe
  // block form a nested block, whose afterEach runs before its parent's.
  const hooks: HookChain = {
    beforeEach: [...outer.beforeEach, ...suite.beforeEach],
    afterEach: outer.isFileLevel
      ? [...outer.afterEach, ...suite.afterEach]
      : [...suite.afterEach, ...outer.afterEach],
  };
  const setupError = await runBeforeAll(suite.beforeAll);
  if (setupError) {
    failTestsIn(suite, setupError);
  } else {
    await runChildren(t, suite, hooks);
  }
  await runAfterAll(suite.afterAll);
  releaseSuite(suite, hooks);
}

async function runChildren(
  t: TestContext,
  suite: Suite,
  hooks: HookChain,
): Promise<void> {
  // In a spent worker, every later test and block of this file is skipped:
  // its results would only show what the earlier test or hook left behind.
  for (const child of suite.children) {
    if (child.type === "suite") {
      const skip = isPoisoned() || child.suite.mode === "skip";
      if (skip) {
        recordNotRun(child.suite);
      }
      await t.test(child.suite.name, { skip }, (nested) =>
        runSuite(nested, child.suite, { ...hooks, isFileLevel: false }),
      );
      continue;
    }
    const identity = { ancestors: child.path, title: child.name };
    if (child.mode === "todo") {
      recordTodo([identity]);
      await t.test(child.name, { todo: true }, () => {});
      continue;
    }
    if (isPoisoned() || child.mode === "skip") {
      recordSkipped([identity]);
      await t.test(child.name, { skip: true }, () => {});
      continue;
    }
    // No node:test timeout: the hooks and the body each have their own
    // deadline, and node:test would start the next test while this one still
    // runs its afterEach hooks. node:test can also end a test early, so the
    // runner waits for its own run of it as well.
    let running: Promise<void> = Promise.resolve();
    await t.test(child.name, () => {
      running = runTest(child, hooks);
      return running;
    });
    await running.catch(() => {});
  }
}

async function runTest(test: TestNode, hooks: HookChain): Promise<void> {
  recordPendingErrorOnFile();
  resetAssertions();
  startTestOutput();
  if (actEnvironmentForFile !== undefined) {
    globals.IS_REACT_ACT_ENVIRONMENT = actEnvironmentForFile;
  }
  setCurrentTestName(fullName(test, " "));
  const identity: TestIdentity = { ancestors: test.path, title: test.name };
  const testScope = {
    name: fullName(test, " > "),
    identity,
    hasEnded: false,
  };

  setRunningTest(test.name);
  const startedAt = realSystemTime();
  let failure = await runInTestScope(testScope, () =>
    runHooksAndBody(test, hooks),
  ).finally(() => setRunningTest(null));
  identity.durationMs = realSystemTime() - startedAt;
  const [assertionError] = takeAssertionErrors();
  if (assertionError) {
    failure ??= { error: assertionError };
  }
  const leak = takeRunningWorkOf(testScope);
  if (leak) {
    failure ??= { error: leak };
  }
  if (pendingUncaught) {
    failure ??= pendingUncaught;
    pendingUncaught = null;
  }
  recordLateLeaks();

  // After every test, passed or not, so that the error names the test that
  // left React stuck and not the next one that renders.
  const stuck = checkReact(`"${testScope.name}"`, REST_SKIPPED);
  failure ??= stuck;

  const output = takeTestOutput();
  if (!failure) {
    recordPassed(identity);
    return;
  }
  recordFailure(testScope.name, failure.error, output, identity);
  throw failure.error;
}

async function runHooksAndBody(
  test: TestNode,
  hooks: HookChain,
): Promise<Failure | null> {
  let failure = await runBeforeEachAndBody(test, hooks.beforeEach);
  await yieldMicrotaskTurnsBeforeAfterEach();
  setTestPhase("afterEach");
  for (const fn of hooks.afterEach) {
    // A hook that never settles would skip every cleanup after it, and the
    // routes and timers it leaves behind would fail the following tests.
    try {
      await runHook(fn);
    } catch (error) {
      failure ??= { error };
    }
  }
  tryTo(() => {
    removeRoutes();
    setTestPhase("between");
  });
  return failure;
}

// jest-circus awaits its own work between a test body and the first afterEach
// hook, so work that the body left in promise chains goes on for that many
// turns before afterEach. A request that app code sends a few awaits after a
// render thus reaches fetch before the unmatched-route check, as under jest.
const MICROTASK_TURNS_BEFORE_AFTER_EACH = 12;

async function yieldMicrotaskTurnsBeforeAfterEach(): Promise<void> {
  for (let turn = 0; turn < MICROTASK_TURNS_BEFORE_AFTER_EACH; turn++) {
    await undefined;
  }
}

// A test that already passed fails when async work it left behind starts
// later, while the file still runs.
function recordLateLeaks(): void {
  for (const { test, error } of takeLateLeaks()) {
    recordLateFailure(test.name, error, test.identity);
  }
}

async function runBeforeEachAndBody(
  test: TestNode,
  beforeEach: TestFunction[],
): Promise<Failure | null> {
  try {
    tryTo(clearCallHistory);
    setTestPhase("beforeEach");
    for (const fn of beforeEach) {
      await runHook(fn);
    }
    tryTo(dropUnmatchedCalls);
    setTestPhase("body");
    const body = test.fn ?? (() => {});
    await withDeadline(
      () => invokeTestFunction(body, "test"),
      test.timeoutMs ?? defaultTestTimeoutMs(),
      "test",
    );
    setTestPhase("afterBody");
    return null;
  } catch (error) {
    setTestPhase("afterBody");
    // A body that ran out of time keeps running. Under a fake clock that
    // advances in real time it also keeps allocating, so its timers go and
    // the real clock comes back before the next test. Any other failure
    // leaves the clock alone, as jest does: a spec may have set it once in
    // beforeAll.
    if (error instanceof TestTimeoutError) {
      tryTo(() => fakeClock().clearAllTimers());
      fakeClock().useRealTimers();
    }
    return { error };
  }
}

// node:test keeps every test it ran until the process ends, and with it the
// callbacks of this tree. Emptied, they no longer hold the spec's functions
// and, through those, every module the file loaded.
function releaseSuite(suite: Suite, hooks: HookChain): void {
  for (const child of suite.children) {
    if (child.type === "test") {
      child.fn = undefined;
    }
  }
  for (const list of [
    suite.children,
    suite.beforeAll,
    suite.afterAll,
    suite.beforeEach,
    suite.afterEach,
    hooks.beforeEach,
    hooks.afterEach,
  ]) {
    list.length = 0;
  }
}

async function resetForNextFile(): Promise<void> {
  finishSnapshots(namesOfTestsWithoutPass());
  // A spy that a file never restored would be undone by the next file's own
  // restoreAllMocks, on top of globals that have been reset since. Spies go
  // first, so that a fake clock a spy wrapped is back in place to be removed.
  moduleMocker.restoreAllMocks();
  fakeClock().useRealTimers();
  restoreTimerGlobals();
  clearPendingTimers();
  trackTimers();
  await flushAndRemoveRoutes();

  resetDocument();
  restoreRealm();
  restoreEnvironment();
  replaceWindowForNextFile();

  restoreSharedPackages();
  restoreSetupMocks();
  restoreCanvasMocks();
  rememberCanvasMocks();
  repositoryReset();

  resetMocksForNextFile();
  evictProjectModules();
  resetClipboard();
  runSetupFiles();
  trackAsyncWrapper();
  rememberCanvasMocks();
  recordRealmBaseline();
}

function resetDocument(): void {
  currentWindow().document.body.innerHTML = "";
  resetFocus();
  resetClipboard();
}

function replaceWindowForNextFile(options?: Record<string, unknown>): void {
  const previous = replaceWindow(options);
  mirrorGlobalsAgain();
  tryTo(() => previous.close());
  // Packages that bind to the window load again, and register their hooks
  // again when they do.
  evictModules((file) => WINDOW_BOUND_PACKAGES.test(file));
  forgetPackageHooks((packageFrame) =>
    WINDOW_BOUND_PACKAGES.test(packageFrame),
  );
}
