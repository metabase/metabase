jest.mock("node:child_process");

const TIMEOUT =
  "`cy.request()` timed out waiting `60000ms` for a response from your server.";
const RESTORE_URL = "http://localhost:4000/api/testing/restore/default";
const UNAVAILABLE = "[restore diagnostics] JVM stack evidence unavailable";
const IDLE_H2_WRITER = `
"MVStore background writer private.db" #8
   java.lang.Thread.State: TIMED_WAITING (on object monitor)
        at java.base@21.0.6/java.lang.Object.wait0(Native Method)
        - waiting on <0x456> (a java.lang.Object)
        at java.base@21.0.6/java.lang.Object.wait(Object.java:366)
        at org.h2.mvstore.MVStore$BackgroundWriterThread.run(MVStore.java:3775)
        - locked <0x456> (a java.lang.Object)
`;

function requestError({
  heading = TIMEOUT,
  method = "POST",
  url = RESTORE_URL,
} = {}) {
  return `${heading}\n\nThe request we sent was:\n\nMethod: ${method}\nURL: ${url}\n\nNo response was received within the timeout.`;
}

/** @param {CypressCommandLine.TestResult["displayError"]} displayError */
function reportDisplayError(displayError) {
  reportRestoreTimeout({ tests: [{ displayError }] }, 4000);
}

/** @param {Partial<import("node:child_process").SpawnSyncReturns<string>>} result */
function mockSpawnResult(result) {
  spawnSync.mockReturnValueOnce({
    pid: 42,
    output: [null, result.stdout ?? "", null],
    stdout: "",
    stderr: "",
    status: 0,
    signal: null,
    ...result,
  });
}

/** @type {typeof import("./restore-diagnostics").reportRestoreTimeout} */
let reportRestoreTimeout;
/** @type {typeof import("./restore-diagnostics").rememberRestoreTimeoutFromLogs} */
let rememberRestoreTimeoutFromLogs;
/** @type {jest.MockedFunction<typeof import("node:child_process").spawnSync>} */
let spawnSync;
/** @type {jest.SpiedFunction<typeof console.warn>} */
let warn;

beforeEach(() => {
  jest.resetModules();
  /** @type {typeof import("node:child_process")} */
  const childProcess = jest.requireMock("node:child_process");
  spawnSync = jest.mocked(childProcess.spawnSync);
  ({
    reportRestoreTimeout,
    rememberRestoreTimeoutFromLogs,
  } = require("./restore-diagnostics"));
  warn = jest.spyOn(console, "warn").mockImplementation(() => {});
});

afterEach(() => {
  warn.mockRestore();
});

it("summarizes the restore before other DB waits, with only fixed stack labels and a possible owner", () => {
  const otherDbWaits = Array.from(
    { length: 12 },
    (_, index) => `
"unrelated-name-${index}" #${index + 10}
   java.lang.Thread.State: BLOCKED (on object monitor)
        at org.h2.mvstore.db.MVTable.lock(MVTable.java:100)
`,
  ).join("");
  mockSpawnResult({ stdout: "731\n" });
  mockSpawnResult({
    stdout: `${IDLE_H2_WRITER}${otherDbWaits}
"private-request-thread" #30
   java.lang.Thread.State: BLOCKED (on object monitor)
        at org.h2.command.dml.RunScriptCommand.update(/private/default.sql:42)
        - waiting to lock <0x123> (a private.Lock)
        at metabase.testing_api.api$restore_app_db_from_snapshot_BANG_.invokeStatic(api.clj:127)
        at metabase.testing_api.api$restore_snapshot_BANG_.invokeStatic(api.clj:142)

"private-owner-thread" #31
   java.lang.Thread.State: RUNNABLE
        at java.base@21.0.6/java.io.FileInputStream.readBytes(Native Method)
        - locked <0x123> (a private.Lock)
        at private.secret.SELECT_FROM_USERS(secret.sql:12)
`,
  });

  reportDisplayError(requestError({ heading: `CypressError: ${TIMEOUT}` }));
  reportDisplayError(requestError());

  expect(spawnSync).toHaveBeenCalledTimes(2);
  expect(spawnSync).toHaveBeenNthCalledWith(
    1,
    "lsof",
    ["-nP", "-t", "-iTCP:4000", "-sTCP:LISTEN"],
    expect.objectContaining({
      shell: false,
      stdio: ["ignore", "pipe", "ignore"],
      timeout: 1000,
      maxBuffer: 4096,
      killSignal: "SIGKILL",
    }),
  );
  expect(spawnSync).toHaveBeenNthCalledWith(
    2,
    "jcmd",
    ["731", "Thread.print", "-l"],
    expect.objectContaining({
      shell: false,
      stdio: ["ignore", "pipe", "ignore"],
      timeout: 2000,
      maxBuffer: 1024 * 1024,
      killSignal: "SIGKILL",
    }),
  );
  expect(warn).toHaveBeenCalledTimes(1);
  expect(warn).toHaveBeenCalledWith(
    [
      "[restore diagnostics] restore (BLOCKED): H2 reload snapshot; reload app DB; restore snapshot",
      "[restore diagnostics] possible lock owner (RUNNABLE): file read",
      "[restore diagnostics] DB wait (BLOCKED): H2 table lock",
      "[restore diagnostics] DB wait (BLOCKED): H2 table lock",
    ].join("\n"),
  );
});

it("captures a restore timeout from the existing request logs when Cypress reports a flake", () => {
  rememberRestoreTimeoutFromLogs(
    [
      {
        type: "cy:request",
        severity: "error",
        message: "POST /api/testing/restore/postgres-writable\nTimed out!",
      },
    ],
    "http://127.0.0.1:4567",
    "4567",
  );
  expect(spawnSync).not.toHaveBeenCalled();
  mockSpawnResult({ stdout: "731\n" });
  mockSpawnResult({
    stdout: `
"restore" #30
   java.lang.Thread.State: WAITING (parking)
        at java.base@25/java.util.concurrent.locks.ReentrantReadWriteLock$WriteLock.lock(ReentrantReadWriteLock.java:959)
        - parking to wait for  <0x123> (a java.util.concurrent.locks.ReentrantReadWriteLock$NonfairSync)
        at metabase.testing_api.api$restore_snapshot_BANG_.invokeStatic(api.clj:140)

"holder" #31
   java.lang.Thread.State: RUNNABLE
        at org.h2.command.ddl.DropDatabase.update(DropDatabase.java:40)

   Locked ownable synchronizers:
        - <0x123> (a java.util.concurrent.locks.ReentrantReadWriteLock$NonfairSync)
`,
  });

  reportRestoreTimeout(
    {
      tests: [
        {
          state: "passed",
          displayError: null,
          attempts: [{ state: "failed" }, { state: "passed" }],
        },
      ],
    },
    "4567",
  );

  expect(spawnSync).toHaveBeenCalledTimes(2);
  expect(spawnSync.mock.calls[0][1]).toContain("-iTCP:4567");
  expect(warn).toHaveBeenCalledWith(
    [
      "[restore diagnostics] restore (WAITING): app DB write lock; restore snapshot",
      "[restore diagnostics] possible lock owner (RUNNABLE): H2 drop objects",
    ].join("\n"),
  );
});

it.each([
  requestError({
    url: "http://remote.example:4000/api/testing/restore/default",
  }),
  requestError({ url: "http://localhost:4001/api/testing/restore/default" }),
  requestError({ url: "http://localhost:4000/api/testing/reset-throttlers" }),
  requestError({ method: "GET" }),
  requestError({ heading: "CypressError: cy.request() failed with HTTP 500" }),
  `${TIMEOUT}\n\nOther error\nMethod: POST\nURL: ${RESTORE_URL}`,
])("ignores an unrelated error %#", (message) => {
  reportDisplayError(message);

  expect(spawnSync).not.toHaveBeenCalled();
  expect(warn).not.toHaveBeenCalled();
});

it("recognizes a matching error message when a failed attempt includes one", () => {
  mockSpawnResult({ stdout: "" });

  reportRestoreTimeout(
    {
      tests: [
        {
          displayError: null,
          attempts: [{ state: "failed", error: { message: requestError() } }],
        },
      ],
    },
    4000,
  );

  expect(spawnSync).toHaveBeenCalledTimes(1);
  expect(warn).toHaveBeenCalledWith(UNAVAILABLE);
});

it("does not inspect the JVM without local restore timeout evidence", () => {
  /** @type {import("cypress-terminal-report/src/types").Log} */
  const timeoutLog = {
    type: "cy:request",
    severity: "error",
    message: "POST /api/testing/restore/default\nTimed out!",
  };
  rememberRestoreTimeoutFromLogs(
    [timeoutLog],
    "http://remote.example:4000",
    4000,
  );
  rememberRestoreTimeoutFromLogs([timeoutLog], "http://localhost:4001", 4000);
  rememberRestoreTimeoutFromLogs(
    [
      { ...timeoutLog, type: "cy:log" },
      { ...timeoutLog, severity: "success" },
      {
        ...timeoutLog,
        message: "POST /api/testing/reset-throttlers\nTimed out!",
      },
      {
        ...timeoutLog,
        message: "POST /api/testing/restore/default\nStatus: 500",
      },
    ],
    "http://localhost:4000",
    4000,
  );
  reportRestoreTimeout(undefined, 4000);
  reportRestoreTimeout(
    {
      tests: [
        {
          state: "passed",
          displayError: null,
          attempts: [{ state: "passed" }],
        },
        {
          state: "passed",
          displayError: null,
          attempts: [{ state: "failed" }, { state: "passed" }],
        },
      ],
    },
    4000,
  );

  expect(spawnSync).not.toHaveBeenCalled();
  expect(warn).not.toHaveBeenCalled();
});

it.each(["731\n732\n", "java", "0", ""])(
  "does not attach without a single valid PID (%#)",
  (stdout) => {
    mockSpawnResult({ stdout });

    reportDisplayError(requestError());
    reportDisplayError(requestError());

    expect(spawnSync).toHaveBeenCalledTimes(1);
    expect(warn).toHaveBeenCalledTimes(1);
    expect(warn).toHaveBeenCalledWith(UNAVAILABLE);
  },
);

it.each([
  {
    status: null,
    error: new Error("private timeout details"),
    stdout: "private partial dump",
  },
  {
    status: 1,
    stderr: "private command error",
    stdout: "private command output",
  },
  {
    status: 0,
    stdout:
      '"private unrelated thread" #31\n   java.lang.Thread.State: RUNNABLE\n        at private.secret.method(secret.java:100)',
  },
  { status: 0, stdout: IDLE_H2_WRITER },
])(
  "reports only the fixed fallback when no useful dump is available (%#)",
  (dump) => {
    mockSpawnResult({ stdout: "731\n" });
    mockSpawnResult(dump);

    reportDisplayError(requestError());

    expect(spawnSync).toHaveBeenCalledTimes(2);
    expect(warn).toHaveBeenCalledTimes(1);
    expect(warn).toHaveBeenCalledWith(UNAVAILABLE);
  },
);

it("ignores subprocess exceptions without exposing them", () => {
  spawnSync.mockImplementationOnce(() => {
    throw new Error("private executable path and args");
  });

  reportDisplayError(requestError());

  expect(spawnSync).toHaveBeenCalledTimes(1);
  expect(warn).toHaveBeenCalledTimes(1);
  expect(warn).toHaveBeenCalledWith(UNAVAILABLE);
});
