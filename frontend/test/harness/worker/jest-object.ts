// The `jest` object and `expect`, built from jest's own packages so that
// matchers, mocks, snapshots and fake timers behave as they do under jest.
import fs from "node:fs";
import { createRequire, isBuiltin } from "node:module";
import path from "node:path";

import {
  type MatcherContext,
  type MatcherFunctionWithContext,
  expect,
} from "expect";
import { type Mock, ModuleMocker } from "jest-mock";
import {
  type Context as SnapshotContext,
  SnapshotState,
  toMatchInlineSnapshot,
  toMatchSnapshot,
  toThrowErrorMatchingInlineSnapshot,
  toThrowErrorMatchingSnapshot,
} from "jest-snapshot";

import { root, runnerDirectory } from "../jest-config.ts";

import {
  exportsOfMock,
  forgetMockExports,
  isMocked,
  moduleKey,
  removeMock,
  requireActualFile,
  setMock,
  setVirtualMock,
  virtualMockKey,
  withoutMocks,
} from "./mocks.ts";
import {
  evictProjectModules,
  putProjectModules,
  takeProjectModules,
} from "./module-cache.ts";
import { resolveForMock } from "./module-hooks.ts";
import { findFile, resolveProjectFile } from "./resolve.ts";
import { recordSnapshots } from "./results.ts";
import {
  noteCanvasContextsUsedInFile,
  resetAllMocksKeepingUnusedCanvasContexts,
} from "./shared-packages.ts";
import {
  type FakeTimersConfig,
  fakeClock,
  realSystemTime,
  useFakeTimers,
} from "./timers.ts";

type UnknownFunction = (...args: unknown[]) => unknown;
type MockOptions = { virtual?: boolean };

export const moduleMocker = new ModuleMocker(globalThis);

let snapshotState: SnapshotState | null = null;
let mocksCreatedDuringCollection: Mock[] | null = null;

/**
 * Installs `expect` with jest's snapshot matchers, and the `jest` object.
 */
export function installJestObject(): void {
  setCurrentTestName("");
  expect.extend({
    toMatchSnapshot: withSnapshotState(toMatchSnapshot),
    toMatchInlineSnapshot: withSnapshotState(toMatchInlineSnapshot),
    toThrowErrorMatchingSnapshot: withSnapshotState(
      toThrowErrorMatchingSnapshot,
    ),
    toThrowErrorMatchingInlineSnapshot: withSnapshotState(
      toThrowErrorMatchingInlineSnapshot,
    ),
  });
  Object.assign(globalThis, { expect, jest: createJestObject() });
}

// jest's --ci gives "none", which fails a test whose snapshot is missing.
const SNAPSHOT_UPDATE_MODES = ["all", "new", "none"] as const;

function snapshotUpdateMode(): (typeof SNAPSHOT_UPDATE_MODES)[number] {
  const mode = process.env.NT_UPDATE_SNAPSHOTS;
  return SNAPSHOT_UPDATE_MODES.find((known) => known === mode) ?? "new";
}

export function startSnapshots(specFile: string): void {
  snapshotState = new SnapshotState(
    path.join(
      path.dirname(specFile),
      "__snapshots__",
      `${path.basename(specFile)}.snap`,
    ),
    {
      updateSnapshot: snapshotUpdateMode(),
      snapshotFormat: { escapeString: false, printBasicPrototype: false },
      rootDir: root,
    },
  );
  expect.setState({ testPath: specFile });
}

/**
 * Saves the file's snapshots as jest-circus does. The snapshots of a test that
 * was skipped or failed are not obsolete. The obsolete ones go from the file
 * when snapshots are updated.
 */
export function finishSnapshots(testsWithoutPass: string[]): void {
  if (!snapshotState) {
    return;
  }
  for (const name of testsWithoutPass) {
    snapshotState.markSnapshotsAsCheckedForTest(name);
  }
  const unchecked = snapshotState.getUncheckedCount();
  const uncheckedKeys = snapshotState.getUncheckedKeys();
  if (unchecked > 0) {
    snapshotState.removeUncheckedKeys();
  }
  const { deleted } = snapshotState.save();
  recordSnapshots({
    added: snapshotState.added,
    matched: snapshotState.matched,
    unmatched: snapshotState.unmatched,
    updated: snapshotState.updated,
    unchecked: deleted ? 0 : unchecked,
    uncheckedKeys,
    fileDeleted: deleted,
  });
  snapshotState = null;
}

let testTimeoutOfFileMs: number | undefined;

/**
 * The timeout that jest.setTimeout gave the running file. It applies to the
 * tests and hooks that run after the call.
 */
export function testTimeoutOfFile(): number | undefined {
  return testTimeoutOfFileMs;
}

export function forgetTestTimeoutOfFile(): void {
  testTimeoutOfFileMs = undefined;
}

/**
 * Clears expect's count of assertions, as jest does when a test starts.
 */
export function resetAssertions(): void {
  expect.extractExpectedAssertionsErrors();
  expect.setState({ suppressedErrors: [] });
}

/**
 * The errors of expect.assertions and expect.hasAssertions for the test that
 * ran, after the errors that matchers held back. jest adds them to the test
 * after its afterEach hooks.
 */
export function takeAssertionErrors(): unknown[] {
  const { suppressedErrors } = expect.getState();
  const expectedAssertionErrors = expect
    .extractExpectedAssertionsErrors()
    .map(({ error }) => error);
  expect.setState({ suppressedErrors: [] });
  return [...suppressedErrors, ...expectedAssertionErrors];
}

/**
 * jest joins the describe path and the test name with single spaces.
 */
export function setCurrentTestName(name: string): void {
  // jest-snapshot extends expect's state with the snapshot state.
  const state = { snapshotState, currentTestName: name };
  expect.setState(state);
}

function withSnapshotState<Expected extends unknown[]>(
  matcher: MatcherFunctionWithContext<SnapshotContext, Expected>,
) {
  return function (
    this: MatcherContext,
    received: unknown,
    ...expected: Expected
  ) {
    // setCurrentTestName puts the snapshot state into every matcher context.
    return matcher.call(this as SnapshotContext, received, ...expected);
  };
}

/**
 * Runs the function and returns the mock functions that jest.fn created
 * meanwhile.
 */
export function collectMocksCreatedDuring(run: () => void): Mock[] {
  const created: Mock[] = [];
  mocksCreatedDuringCollection = created;
  try {
    run();
  } finally {
    mocksCreatedDuringCollection = null;
  }
  return created;
}

function createJestObject() {
  const jest = {
    fn: (implementation?: UnknownFunction) => {
      const mock = moduleMocker.fn(implementation);
      mocksCreatedDuringCollection?.push(mock);
      return mock;
    },
    spyOn: moduleMocker.spyOn.bind(moduleMocker),
    mocked: <T>(value: T) => value,
    isMockFunction: moduleMocker.isMockFunction.bind(moduleMocker),
    clearAllMocks: () => {
      noteCanvasContextsUsedInFile();
      moduleMocker.clearAllMocks();
    },
    resetAllMocks: () =>
      resetAllMocksKeepingUnusedCanvasContexts(() =>
        moduleMocker.resetAllMocks(),
      ),
    restoreAllMocks: () => moduleMocker.restoreAllMocks(),
    replaceProperty: moduleMocker.replaceProperty.bind(moduleMocker),
    mock: (id: string, factory?: () => unknown, options?: MockOptions) => {
      mockModule(id, factory, options);
      return jest;
    },
    doMock: (id: string, factory?: () => unknown, options?: MockOptions) => {
      mockModule(id, factory, options);
      return jest;
    },
    unmock: (id: string) => {
      removeMock(resolveFrom(id, callerFile()));
      return jest;
    },
    requireActual,
    requireMock: (id: string) => {
      const from = callerFile();
      const key = resolveFrom(id, from);
      return isMocked(key) ? exportsOfMock(key) : createRequire(from)(key);
    },
    // Project modules evaluate again on their next require. Packages stay, as
    // they do between files, so React and Testing Library keep one copy.
    resetModules: () => {
      evictProjectModules();
      forgetMockExports();
      return jest;
    },
    isolateModules: (fn: () => void) => {
      const outer = takeProjectModules();
      try {
        fn();
      } finally {
        putProjectModules(outer);
      }
    },
    isolateModulesAsync: async (fn: () => Promise<void>) => {
      const outer = takeProjectModules();
      try {
        await fn();
      } finally {
        putProjectModules(outer);
      }
    },
    useFakeTimers: (config?: FakeTimersConfig) => {
      useFakeTimers(config);
      return jest;
    },
    useRealTimers: () => {
      fakeClock().useRealTimers();
      return jest;
    },
    advanceTimersByTime: (ms: number) => fakeClock().advanceTimersByTime(ms),
    advanceTimersByTimeAsync: (ms: number) =>
      fakeClock().advanceTimersByTimeAsync(ms),
    runAllTimers: () => fakeClock().runAllTimers(),
    runAllTimersAsync: () => fakeClock().runAllTimersAsync(),
    runOnlyPendingTimers: () => fakeClock().runOnlyPendingTimers(),
    runOnlyPendingTimersAsync: () => fakeClock().runOnlyPendingTimersAsync(),
    advanceTimersToNextTimer: (steps?: number) =>
      fakeClock().advanceTimersToNextTimer(steps),
    clearAllTimers: () => fakeClock().clearAllTimers(),
    getTimerCount: () => fakeClock().getTimerCount(),
    setSystemTime: (now?: number | Date) => fakeClock().setSystemTime(now),
    getRealSystemTime: () => realSystemTime(),
    now: () => fakeClock().now(),
    retryTimes: () => jest,
    setTimeout: (timeoutMs: number) => {
      testTimeoutOfFileMs = timeoutMs;
      return jest;
    },
  };
  return jest;
}

function requireActual(id: string): unknown {
  const key = resolveFrom(id, callerFile());
  if (key.startsWith("node:")) {
    return process.getBuiltinModule(key);
  }
  return requireActualFile(key);
}

function mockModule(
  id: string,
  factory?: () => unknown,
  options?: MockOptions,
): void {
  const from = callerFile();
  // A virtual mock stands for a module that does not exist, so it cannot be
  // resolved.
  if (options?.virtual) {
    setVirtualMock(virtualMockKey(id, from), factory ?? (() => ({})));
    return;
  }
  const key = resolveFrom(id, from);
  if (factory) {
    setMock(key, factory);
    return;
  }
  const manualMock = findFile(
    path
      .join(path.dirname(key), "__mocks__", path.basename(key))
      .replace(/\.[jt]sx?$/, ""),
  );
  if (manualMock) {
    setMock(key, () => createRequire(from)(manualMock));
  } else if (key.startsWith("node:")) {
    // The loader remembers what a parent resolved a request to, and for a
    // builtin that is now the stub, so the real module comes from the process.
    setMock(key, () => automock(process.getBuiltinModule(key)));
  } else {
    setMock(key, () => withoutMocks(() => automock(requireActualFile(key))));
  }
}

function automock(actual: unknown): unknown {
  const metadata = moduleMocker.getMetadata(actual);
  return metadata ? moduleMocker.generateFromMetadata(metadata) : actual;
}

function resolveFrom(id: string, from: string): string {
  if (isBuiltin(id)) {
    return moduleKey(id, "");
  }
  return resolveProjectFile(id, from) ?? resolveForMock(id, from);
}

// The file of the code that called into the jest object, for relative module
// ids.
function callerFile(): string {
  for (const frame of (new Error().stack ?? "").split("\n").slice(1)) {
    const match = frame.match(/\(?(?:file:\/\/)?(\/[^:)]+):\d+:\d+\)?$/);
    if (
      match &&
      !match[1].startsWith(runnerDirectory + path.sep) &&
      fs.existsSync(match[1])
    ) {
      return match[1];
    }
  }
  return path.join(root, "index.js");
}
