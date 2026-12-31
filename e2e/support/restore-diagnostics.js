const { spawnSync } = require("node:child_process");

const PREFIX = "[restore diagnostics]";
const LOCAL_BACKEND_URL =
  /^http:\/\/(?:localhost|127\.0\.0\.1|\[::1\]):(\d+)\/?$/;
const RESTORE_TIMEOUT_LOG =
  /^POST \/api\/testing\/restore\/[\w-]+\nTimed out!$/;
const REQUEST_TIMEOUT =
  /^[ \t]*(?:CypressError: )?`cy\.request\(\)` timed out waiting `\d+ms` for a response from your server\.[ \t]*\r?\n(?:[ \t]*\r?\n)*(?:[ \t]*The request we sent was:[ \t]*\r?\n(?:[ \t]*\r?\n)*)?[ \t]*Method: POST[ \t]*\r?\n[ \t]*URL: http:\/\/(?:localhost|127\.0\.0\.1|\[::1\]):(\d+)\/api\/testing\/restore\/[\w-]+[ \t]*$/m;

// Translate known stack symbols to fixed labels; no dump text goes to CI logs.
/** @type {[RegExp, string][]} */
const restoreFrames = [
  [
    /^metabase\.search\.ingestion\$await_pending_updates_BANG_\./,
    "drain search updates",
  ],
  [
    /^metabase\.testing_api\.api\$reset_app_db_connection_pool_BANG_\./,
    "reset app DB pool",
  ],
  [
    /^metabase\.testing_api\.api\$restore_app_db_from_snapshot_BANG_\./,
    "reload app DB",
  ],
  [/^metabase\.testing_api\.api\$restore_snapshot_BANG_\./, "restore snapshot"],
  [
    /^metabase\.search\.core\$sync_from_restored_db_BANG_\./,
    "sync restored search index",
  ],
];
/** @type {[RegExp, string][]} */
const dbFrames = [
  [/^org\.h2\.command\.ddl\.DropDatabase\.update$/, "H2 drop objects"],
  [/^org\.h2\.command\.dml\.RunScriptCommand\./, "H2 reload snapshot"],
  [/^org\.h2\.mvstore\.db\.MVTable\.(?:lock|doLock\d*)$/, "H2 table lock"],
  [/^org\.h2\.mvstore\.tx\.Transaction\.waitFor$/, "H2 transaction wait"],
  [/^org\.h2\./, "H2"],
  [/^metabase\.app_db\.core\$recompile_h2_views_BANG_\./, "recompile H2 views"],
  [/^metabase\.app_db\.connection[.$]/, "app DB connection"],
  [/^com\.mchange\.v2\.c3p0\./, "app DB pool"],
];
/** @type {[RegExp, string][]} */
const contextFrames = [
  [
    /^java\.util\.concurrent\.locks\.ReentrantReadWriteLock\$WriteLock\.lock$/,
    "app DB write lock",
  ],
  [
    /^java\.util\.concurrent\.locks\.ReentrantReadWriteLock\$ReadLock\.lock$/,
    "app DB read lock",
  ],
  [/^java\.io\.FileInputStream\.read/, "file read"],
];

const objectWaitFrame = /^java\.lang\.Object\.wait0?$/;

let reported = false;
/** @type {string | undefined} */
let loggedTimeoutPort;

/**
 * Cypress 15.21 strips attempt errors from after:spec; retain only the match from the existing per-attempt logs.
 * @param {import("cypress-terminal-report/src/types").Log[]} logs
 * @param {string | undefined} backendUrl
 * @param {number | string} port
 */
function rememberRestoreTimeoutFromLogs(logs, backendUrl, port) {
  if (reported || loggedTimeoutPort || !Array.isArray(logs)) {
    return;
  }
  const portText = String(port);
  if (LOCAL_BACKEND_URL.exec(backendUrl ?? "")?.[1] !== portText) {
    return;
  }
  if (
    logs.some(
      (log) =>
        log?.type === "cy:request" &&
        log.severity === "error" &&
        typeof log.message === "string" &&
        RESTORE_TIMEOUT_LOG.test(log.message),
    )
  ) {
    loggedTimeoutPort = portText;
  }
}

/** @param {string} dump */
function summarizeDump(dump) {
  const threads = dump
    .split(/^(?=")/m)
    .filter((stack) => /^".*"[ \t]+#\d+/.test(stack))
    .flatMap((stack) => {
      const state = stack.match(
        /^[ \t]+java\.lang\.Thread\.State: (BLOCKED|WAITING|TIMED_WAITING|RUNNABLE|NEW|TERMINATED)\b/m,
      )?.[1];
      const symbols = Array.from(
        stack.matchAll(/^[ \t]+at ([^\s(]+)\(/gm),
        ([, frameName]) => frameName.slice(frameName.lastIndexOf("/") + 1),
      );
      if (
        state === "TIMED_WAITING" &&
        objectWaitFrame.test(symbols[0] ?? "") &&
        symbols.find((symbol) => !objectWaitFrame.test(symbol)) ===
          "org.h2.mvstore.MVStore$BackgroundWriterThread.run"
      ) {
        return [];
      }
      /** @type {Set<string>} */
      const labels = new Set();
      let restore = false;
      let db = false;
      for (const symbol of symbols) {
        const phase = restoreFrames.find(([pattern]) => pattern.test(symbol));
        const database = dbFrames.find(([pattern]) => pattern.test(symbol));
        restore ||= !!phase;
        db ||= !!database;
        const frame =
          phase ??
          database ??
          contextFrames.find(([pattern]) => pattern.test(symbol));
        if (frame) {
          labels.add(frame[1]);
        }
      }
      return [{ stack, state, labels, restore, db }];
    });

  const restores = threads.filter((thread) => thread.restore).slice(0, 2);
  const dbWaits = threads
    .filter(
      ({ restore, db, state }) =>
        !restore &&
        db &&
        (state === "BLOCKED" ||
          state === "WAITING" ||
          state === "TIMED_WAITING"),
    )
    .slice(0, 2);
  const waiters = restores.length ? restores : dbWaits;
  const waitedLocks = new Set(
    waiters.flatMap(({ stack }) =>
      Array.from(
        stack.matchAll(
          /^[ \t]+- (?:waiting to lock|parking to wait for)[ \t]+<(0x[0-9a-f]+)>/gm,
        ),
        ([, id]) => id,
      ),
    ),
  );
  const owners = threads
    .filter(
      ({ stack, restore }) =>
        !restore &&
        Array.from(
          stack.matchAll(/^[ \t]+-[ \t]+(?:locked[ \t]+)?<(0x[0-9a-f]+)>/gm),
        ).some(([, id]) => waitedLocks.has(id)),
    )
    .slice(0, 2);

  return [
    ...restores.map(formatThread("restore")),
    ...owners.map(formatThread("possible lock owner")),
    ...dbWaits
      .filter((thread) => !owners.includes(thread))
      .map(formatThread("DB wait")),
  ].join("\n");
}

/** @param {string} role */
function formatThread(role) {
  /** @param {{state?: string, labels: Set<string>}} thread */
  return ({ state, labels }) => {
    const frames = [...labels].slice(0, 12).join("; ");
    return `${PREFIX} ${role} (${state ?? "state unknown"}): ${frames || "no recognized frames"}`;
  };
}

/**
 * @param {string} executable
 * @param {string[]} args
 * @param {number} timeout
 * @param {number} maxBuffer
 */
function readCommand(executable, args, timeout, maxBuffer) {
  const { status, error, stdout } = spawnSync(executable, args, {
    encoding: "utf8",
    shell: false,
    stdio: ["ignore", "pipe", "ignore"],
    killSignal: "SIGKILL",
    timeout,
    maxBuffer,
  });
  return !error && status === 0 ? stdout : "";
}

/** @param {string} port */
function captureSummary(port) {
  try {
    const pid = readCommand(
      "lsof",
      ["-nP", "-t", `-iTCP:${port}`, "-sTCP:LISTEN"],
      1000,
      4096,
    ).trim();
    if (/^[1-9]\d*$/.test(pid)) {
      return summarizeDump(
        readCommand("jcmd", [pid, "Thread.print", "-l"], 2000, 1024 * 1024),
      );
    }
  } catch {
    return "";
  }
  return "";
}

/**
 * Log a bounded stack summary for the first local restore request timeout.
 * @param {{tests?: (Partial<Pick<CypressCommandLine.TestResult, "displayError" | "state">> & {attempts?: (CypressCommandLine.AttemptResult & {error?: {message?: string} | null})[]})[]} | undefined} results
 * @param {number | string} port
 */
function reportRestoreTimeout(results, port) {
  if (reported) {
    return;
  }

  try {
    const portText = String(port);
    /** @param {string | null | undefined} message */
    const matches = (message) =>
      typeof message === "string" &&
      REQUEST_TIMEOUT.exec(message)?.[1] === portText;
    if (
      loggedTimeoutPort !== portText &&
      !results?.tests?.some(
        (test) =>
          matches(test.displayError) ||
          test.attempts?.some(
            (attempt) =>
              attempt.state === "failed" && matches(attempt.error?.message),
          ),
      )
    ) {
      return;
    }

    reported = true;
    const summary = captureSummary(portText);
    console.warn(summary || `${PREFIX} JVM stack evidence unavailable`);
  } catch {
    // Diagnostics must not affect the spec result.
  }
}

module.exports = { rememberRestoreTimeoutFromLogs, reportRestoreTimeout };
