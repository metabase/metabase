import { spawn } from "node:child_process";
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import {
  type RequestListener,
  type Server,
  createServer as createHttpServer,
} from "node:http";
import { createConnection, createServer as createNetServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { load } from "js-yaml";

import {
  type HostAppCombination,
  buildCombinationsFromEnv,
  runSdkHostApps,
} from "./run-sdk-host-apps";

type RecordedRequest = {
  headers: Record<string, string | string[] | undefined>;
  body: unknown;
};

function getFreePort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const server = createNetServer();
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const address = server.address();
      if (!address || typeof address === "string") {
        server.close();
        reject(new Error("Failed to allocate port"));
        return;
      }
      const { port } = address;
      server.close((error) => {
        if (error) {
          reject(error);
        } else {
          resolve(port);
        }
      });
    });
  });
}

function isPortOpen(port: number): Promise<boolean> {
  return new Promise((resolve) => {
    const socket = createConnection({ host: "127.0.0.1", port });
    const done = (connected: boolean) => {
      socket.removeAllListeners();
      socket.destroy();
      resolve(connected);
    };
    socket.setTimeout(300, () => done(false));
    socket.once("connect", () => done(true));
    socket.once("error", () => done(false));
  });
}

function isPidAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

async function waitForFile(filePath: string, timeoutMs = 5_000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (existsSync(filePath)) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
  throw new Error(`Timed out waiting for ${filePath}`);
}

function startHttpServer(
  handler: RequestListener,
): Promise<{ server: Server; url: string }> {
  return new Promise((resolve, reject) => {
    const server = createHttpServer(handler);
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const address = server.address();
      if (!address || typeof address === "string") {
        server.close();
        reject(new Error("Failed to start HTTP server"));
        return;
      }
      resolve({ server, url: `http://127.0.0.1:${address.port}` });
    });
  });
}

function closeServer(server: Server): Promise<void> {
  return new Promise((resolve) => server.close(() => resolve()));
}

function writeScript(dir: string, name: string, source: string): string {
  const filePath = join(dir, name);
  writeFileSync(filePath, source, "utf8");
  return filePath;
}

function makeServerScript(
  dir: string,
  name: string,
  body: string,
  options?: { pidFile?: string; markerFile?: string },
): string {
  const pidLine = options?.pidFile
    ? `require("node:fs").writeFileSync(${JSON.stringify(options.pidFile)}, String(process.pid));`
    : "";
  const markerLine = options?.markerFile
    ? `require("node:fs").writeFileSync(${JSON.stringify(options.markerFile)}, "launched");`
    : "";
  return writeScript(
    dir,
    name,
    `
${markerLine}
${pidLine}
const http = require("node:http");
const port = Number(process.env.CLIENT_PORT);
const server = http.createServer((_req, res) => {
  res.writeHead(200, { "Content-Type": "text/html" });
  res.end(${JSON.stringify(body)});
});
server.listen(port, "127.0.0.1");
`,
  );
}

function makeFinishedResultLine(totalFailed: number, totalTests: number) {
  return `
if (process.env.CYPRESS_RESULT_FILE) {
  require("node:fs").writeFileSync(
    process.env.CYPRESS_RESULT_FILE,
    JSON.stringify({ status: "finished", totalFailed: ${totalFailed}, totalTests: ${totalTests} }),
  );
}
`;
}

function parseBodyTests(
  body: unknown,
): Array<{ name: string; status?: string }> {
  if (
    typeof body !== "object" ||
    body === null ||
    !("tests" in body) ||
    !Array.isArray(body.tests)
  ) {
    throw new Error(
      `Expected payload with tests array, got: ${JSON.stringify(body)}`,
    );
  }
  return body.tests.map((item: unknown) => {
    if (
      typeof item !== "object" ||
      item === null ||
      !("name" in item) ||
      typeof item.name !== "string"
    ) {
      throw new Error(`Invalid test entry: ${JSON.stringify(item)}`);
    }
    const status =
      "status" in item && typeof item.status === "string"
        ? item.status
        : undefined;
    return { name: item.name, status };
  });
}

describe("runSdkHostApps", () => {
  const tempDirs: string[] = [];
  const servers: Server[] = [];
  const orphanPids: number[] = [];
  const envBackups: Array<{ key: string; previous: string | undefined }> = [];

  const setEnv = (overrides: Record<string, string | undefined>) => {
    for (const [key, value] of Object.entries(overrides)) {
      envBackups.push({ key, previous: process.env[key] });
      if (value === undefined) {
        delete process.env[key];
      } else {
        process.env[key] = value;
      }
    }
  };

  const makeWorkspace = () => {
    const dir = mkdtempSync(join(tmpdir(), "run-sdk-host-apps-test-"));
    tempDirs.push(dir);
    return dir;
  };

  afterEach(async () => {
    while (orphanPids.length > 0) {
      const pid = orphanPids.pop()!;
      try {
        process.kill(-pid, "SIGKILL");
      } catch {
        try {
          process.kill(pid, "SIGKILL");
        } catch {
          // Process already exited.
        }
      }
    }
    while (servers.length > 0) {
      await closeServer(servers.pop()!);
    }
    while (envBackups.length > 0) {
      const { key, previous } = envBackups.pop()!;
      if (previous === undefined) {
        delete process.env[key];
      } else {
        process.env[key] = previous;
      }
    }
    while (tempDirs.length > 0) {
      rmSync(tempDirs.pop()!, { recursive: true, force: true });
    }
  });

  const makeCombo = (
    workspaceDir: string,
    port: number,
    overrides: Partial<HostAppCombination> & {
      suite: string;
      environment: string;
      appScript: string;
      testScript: string;
    },
  ): HostAppCombination => ({
    suite: overrides.suite,
    environment: overrides.environment,
    appRunCommand: `${JSON.stringify(process.execPath)} ${JSON.stringify(overrides.appScript)}`,
    appCwd: workspaceDir,
    appEnv: {
      PATH: process.env.PATH ?? "",
      CLIENT_PORT: String(port),
      ...overrides.appEnv,
    },
    port,
    testCommand: [process.execPath, overrides.testScript],
    testEnv: {
      CLIENT_PORT: String(port),
      ...overrides.testEnv,
    },
  });

  it("kills a timed-out delayed-bind process group (even a SIGTERM-ignoring grandchild) and continues to the next host app", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const observedBodyFile = join(workspace, "observed-body.txt");

    // Grandchild ignores SIGTERM and attempts to bind CLIENT_PORT after the
    // first combination's readiness timeout expires.
    const grandchildScript = writeScript(
      workspace,
      "delayed-grandchild.js",
      `
const http = require("node:http");
process.on("SIGTERM", () => {});
setTimeout(() => {
  const server = http.createServer((_req, res) => {
    res.writeHead(200, { "Content-Type": "text/html" });
    res.end("stale-server");
  });
  server.listen(Number(process.env.CLIENT_PORT), "127.0.0.1");
}, 400);
setInterval(() => {}, 1000);
`,
    );
    const slowParentScript = writeScript(
      workspace,
      "slow-parent.js",
      `
const { spawn } = require("node:child_process");
spawn(process.execPath, [${JSON.stringify(grandchildScript)}], {
  stdio: "inherit",
  env: process.env,
});
setInterval(() => {}, 1000);
`,
    );
    const freshServerScript = makeServerScript(
      workspace,
      "fresh-server.js",
      "fresh-server",
    );
    const verifyBodyScript = writeScript(
      workspace,
      "verify-body.js",
      `
const fs = require("node:fs");
(async () => {
  await new Promise((r) => setTimeout(r, 450));
  const res = await fetch("http://127.0.0.1:" + process.env.CLIENT_PORT);
  const text = await res.text();
  fs.writeFileSync(${JSON.stringify(observedBodyFile)}, text);
  if (text !== "fresh-server") {
    process.exit(1);
  }
  ${makeFinishedResultLine(0, 1)}
})();
`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-slow",
            environment: "production",
            appScript: slowParentScript,
            testScript: verifyBodyScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-fresh",
            environment: "production",
            appScript: freshServerScript,
            testScript: verifyBodyScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 150,
        pollIntervalMs: 30,
        termTimeoutMs: 250,
        killTimeoutMs: 1_000,
      });

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual([
        "suite-slow (production): launch failed",
      ]);
      expect(readFileSync(observedBodyFile, "utf8")).toBe("fresh-server");
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("aborts readiness immediately when a host app exits early", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");

    const crashScript = writeScript(workspace, "crash.js", "process.exit(2);");
    const noopTest = writeScript(
      workspace,
      "noop-test.js",
      `${makeFinishedResultLine(0, 1)} process.exit(0);`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    const startedAt = Date.now();
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-crash",
            environment: "development",
            appScript: crashScript,
            testScript: noopTest,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 30_000,
        pollIntervalMs: 5_000,
      });

      expect(Date.now() - startedAt).toBeLessThan(5_000);
      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual([
        "suite-crash (development): launch failed",
      ]);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("marks the run incomplete when a test child crashes with SIGKILL after recording a quarantined failure", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const quarantineFile = join(workspace, "quarantine.jsonl");

    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const sigkillAfterRecordScript = writeScript(
      workspace,
      "sigkill-after-record.js",
      `
const fs = require("node:fs");
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "t1", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
);
process.kill(process.pid, "SIGKILL");
`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: sigkillAfterRecordScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: quarantineFile,
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual(["suite-a (production)"]);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      logSpy.mockRestore();
    }
  });

  it("preserves recording bytes in an uploadable fallback path and marks incomplete when primary staging fails", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const quarantineFile = join(workspace, "quarantine.jsonl");
    const secondRanFile = join(workspace, "second-ran.txt");

    const serverScript = makeServerScript(workspace, "server.js", "ok");
    // Simulate a finished failure whose primary staging breaks because a
    // regular file occupies `./cypress-artifacts`.
    const failingWithBrokenArtifactsScript = writeScript(
      workspace,
      "fail-broken-artifacts.js",
      `
const fs = require("node:fs");
const path = require("node:path");
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "t1", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
);
fs.mkdirSync(path.join(process.cwd(), "cypress"), { recursive: true });
fs.writeFileSync(path.join(process.cwd(), "cypress", "video.mp4"), "real-video-bytes");
fs.writeFileSync(path.join(process.cwd(), "cypress-artifacts"), "not-a-dir");
${makeFinishedResultLine(1, 2)}
process.exit(1);
`,
    );
    const passingScript = writeScript(
      workspace,
      "pass.js",
      `
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(secondRanFile)}, "yes");
${makeFinishedResultLine(0, 2)}
process.exit(0);
`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: failingWithBrokenArtifactsScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-b",
            environment: "production",
            appScript: serverScript,
            testScript: passingScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: quarantineFile,
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual(["suite-a (production)"]);
      expect(existsSync(secondRanFile)).toBe(true);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
      expect(
        readFileSync(
          join(
            workspace,
            "cypress-artifacts-fallback",
            "suite-a-production",
            "video.mp4",
          ),
          "utf8",
        ),
      ).toBe("real-video-bytes");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("writes incomplete=false and stages per-combination Cypress artifacts on a completed assertion failure", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const quarantineFile = join(workspace, "quarantine.jsonl");

    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const failingScript = writeScript(
      workspace,
      "fail-clean.js",
      `
const fs = require("node:fs");
const path = require("node:path");
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "t1", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
);
fs.mkdirSync(path.join(process.cwd(), "cypress"), { recursive: true });
fs.writeFileSync(path.join(process.cwd(), "cypress", "shot.png"), "png-bytes");
${makeFinishedResultLine(1, 2)}
process.exit(1);
`,
    );
    const passingScript = writeScript(
      workspace,
      "pass.js",
      `${makeFinishedResultLine(0, 2)} process.exit(0);`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: failingScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-b",
            environment: "development",
            appScript: serverScript,
            testScript: passingScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: quarantineFile,
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(false);
      expect(result.failedRuns).toEqual(["suite-a (production)"]);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=false\n");
      expect(
        readFileSync(
          join(
            workspace,
            "cypress-artifacts",
            "suite-a-production",
            "shot.png",
          ),
          "utf8",
        ),
      ).toBe("png-bytes");
    } finally {
      logSpy.mockRestore();
    }
  });

  it("marks the run incomplete when a quarantine record is truncated even if line count matches totalFailed", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const truncatedRecordScript = writeScript(
      workspace,
      "truncated-record.js",
      `${makeFinishedResultLine(2, 4)}
require("node:fs").appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "valid-one", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n" + '{"test_name":"truncated\\n',
);
process.exit(1);`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: truncatedRecordScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      logSpy.mockRestore();
    }
  });

  it("marks the run incomplete when a ready host app exits unexpectedly during tests", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const crashHostScript = writeScript(
      workspace,
      "host-dies-mid-test.js",
      `
const http = require("node:http");
const server = http.createServer((req, res) => {
  if (req.url === "/die") {
    res.writeHead(200);
    res.end("bye");
    setTimeout(() => process.exit(23), 10);
    return;
  }
  res.writeHead(200, { "Content-Type": "text/html" });
  res.end("ready");
});
server.listen(Number(process.env.CLIENT_PORT), "127.0.0.1");
`,
    );
    const triggerHostCrashTestScript = writeScript(
      workspace,
      "trigger-host-crash.js",
      `
const fs = require("node:fs");
(async () => {
  await fetch("http://127.0.0.1:" + process.env.CLIENT_PORT + "/die");
  await new Promise((r) => setTimeout(r, 150));
  fs.appendFileSync(
    process.env.QUARANTINE_FAILURES_FILE,
    JSON.stringify({ test_name: "t1", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
  );
  ${makeFinishedResultLine(1, 2)}
  process.exit(1);
})();
`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: crashHostScript,
            testScript: triggerHostCrashTestScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual([
        "suite-a (production): host exited unexpectedly",
      ]);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("reaps an owned detached worker spawned by a test command before starting the next combination", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const workerPidFile = join(workspace, "detached-worker.pid");
    const observedAliveInNextFile = join(workspace, "worker-alive-in-next.txt");

    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const detachedWorkerScript = writeScript(
      workspace,
      "detached-worker.js",
      `
require("node:fs").writeFileSync(${JSON.stringify(workerPidFile)}, String(process.pid));
process.on("SIGTERM", () => {});
setInterval(() => {}, 1000);
`,
    );
    const spawnDetachedTestScript = writeScript(
      workspace,
      "spawn-detached-test.js",
      `
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const worker = spawn(process.execPath, [${JSON.stringify(detachedWorkerScript)}], {
  detached: true,
  stdio: "ignore",
  env: process.env,
});
worker.unref();
(async () => {
  const deadline = Date.now() + 3000;
  while (!fs.existsSync(${JSON.stringify(workerPidFile)}) && Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 20));
  }
  ${makeFinishedResultLine(0, 1)}
  process.exit(0);
})();
`,
    );
    const checkWorkerGoneTestScript = writeScript(
      workspace,
      "check-worker-gone.js",
      `
const fs = require("node:fs");
const pid = Number(fs.readFileSync(${JSON.stringify(workerPidFile)}, "utf8"));
let alive = false;
try {
  process.kill(pid, 0);
  alive = true;
} catch {}
fs.writeFileSync(${JSON.stringify(observedAliveInNextFile)}, String(alive));
${makeFinishedResultLine(0, 1)}
process.exit(0);
`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: spawnDetachedTestScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-b",
            environment: "production",
            appScript: serverScript,
            testScript: checkWorkerGoneTestScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
        termTimeoutMs: 200,
        killTimeoutMs: 1_000,
      });

      const workerPid = Number(readFileSync(workerPidFile, "utf8"));
      orphanPids.push(workerPid);
      expect(readFileSync(observedAliveInNextFile, "utf8")).toBe("false");
      expect(isPidAlive(workerPid)).toBe(false);
      expect(result.incomplete).toBe(false);
      expect(result.failedRuns).toEqual([]);
    } finally {
      logSpy.mockRestore();
    }
  });

  it("marks the run incomplete when Cypress exits non-zero without recording all failures", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const crashTestScript = writeScript(
      workspace,
      "crash-test.js",
      `${makeFinishedResultLine(2, 4)}
require("node:fs").appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "only-one", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
);
process.exit(1);`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: crashTestScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      logSpy.mockRestore();
    }
  });

  it("reaps a timed-out test process group and still runs the next combination", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const hungPidFile = join(workspace, "hung-test.pid");
    const secondRanFile = join(workspace, "second-ran.txt");

    const serverScript = makeServerScript(workspace, "server.js", "ok");
    const hungTestScript = writeScript(
      workspace,
      "hung-test.js",
      `
require("node:fs").writeFileSync(${JSON.stringify(hungPidFile)}, String(process.pid));
process.on("SIGTERM", () => {});
setInterval(() => {}, 1000);
`,
    );
    const passScript = writeScript(
      workspace,
      "pass-second.js",
      `
require("node:fs").writeFileSync(${JSON.stringify(secondRanFile)}, "yes");
${makeFinishedResultLine(0, 1)}
process.exit(0);
`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-hang",
            environment: "production",
            appScript: serverScript,
            testScript: hungTestScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-next",
            environment: "production",
            appScript: serverScript,
            testScript: passScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        testTimeoutMs: 200,
        pollIntervalMs: 30,
        termTimeoutMs: 200,
        killTimeoutMs: 1_000,
      });

      const hungPid = Number(readFileSync(hungPidFile, "utf8"));
      expect(isPidAlive(hungPid)).toBe(false);
      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual(["suite-hang (production): timed out"]);
      expect(existsSync(secondRanFile)).toBe(true);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("preserves earlier combinations' verified quarantine records even if a later combination truncates the shared path", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const quarantineFile = join(workspace, "quarantine.jsonl");
    const serverScript = makeServerScript(workspace, "server.js", "ok");

    const firstFailScript = writeScript(
      workspace,
      "first-two-failures.js",
      `
const fs = require("node:fs");
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "quarantined-fail", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n" +
  JSON.stringify({ test_name: "unquarantined-fail", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
);
${makeFinishedResultLine(2, 4)}
process.exit(1);
`,
    );
    const secondPassTruncatingSharedScript = writeScript(
      workspace,
      "second-pass-truncates-shared.js",
      `
const fs = require("node:fs");
// Attempt to overwrite the final gate file during a passing combination.
fs.writeFileSync(${JSON.stringify(quarantineFile)}, "");
${makeFinishedResultLine(0, 4)}
process.exit(0);
`,
    );

    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: serverScript,
            testScript: firstFailScript,
          }),
          makeCombo(workspace, port, {
            suite: "suite-b",
            environment: "production",
            appScript: serverScript,
            testScript: secondPassTruncatingSharedScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: quarantineFile,
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(false);
      expect(result.failedRuns).toEqual(["suite-a (production)"]);
      const writtenRecords: unknown[] = readFileSync(quarantineFile, "utf8")
        .trim()
        .split("\n")
        .map((line): unknown => JSON.parse(line));
      expect(writtenRecords).toEqual([
        {
          test_name: "quarantined-fail",
          test_path: "s",
          file_path: "f.cy.spec.ts",
        },
        {
          test_name: "unquarantined-fail",
          test_path: "s",
          file_path: "f.cy.spec.ts",
        },
      ]);
    } finally {
      logSpy.mockRestore();
    }
  });

  it("marks the run incomplete when the HTTP worker dies during tests even while its launcher stays alive", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");

    const httpWorkerScript = writeScript(
      workspace,
      "http-worker-dies.js",
      `
const http = require("node:http");
const server = http.createServer((req, res) => {
  if (req.url === "/die") {
    res.writeHead(200);
    res.end("bye");
    server.close(() => process.exit(23));
    return;
  }
  res.writeHead(200, { "Content-Type": "text/html" });
  res.end("ready");
});
server.listen(Number(process.env.CLIENT_PORT), "127.0.0.1");
`,
    );
    // Keep the launcher alive after its HTTP worker exits.
    const launcherScript = writeScript(
      workspace,
      "live-launcher.js",
      `
const { spawn } = require("node:child_process");
spawn(process.execPath, [${JSON.stringify(httpWorkerScript)}], {
  stdio: "inherit",
  env: process.env,
});
setInterval(() => {}, 1000);
`,
    );
    const triggerWorkerDeathTestScript = writeScript(
      workspace,
      "trigger-worker-death.js",
      `
const fs = require("node:fs");
(async () => {
  await fetch("http://127.0.0.1:" + process.env.CLIENT_PORT + "/die");
  await new Promise((r) => setTimeout(r, 150));
  fs.appendFileSync(
    process.env.QUARANTINE_FAILURES_FILE,
    JSON.stringify({ test_name: "t1", test_path: "s", file_path: "f.cy.spec.ts" }) + "\\n",
  );
  ${makeFinishedResultLine(1, 2)}
  process.exit(1);
})();
`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port, {
            suite: "suite-a",
            environment: "production",
            appScript: launcherScript,
            testScript: triggerWorkerDeathTestScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual([
        "suite-a (production): host stopped listening",
      ]);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("reaps both the host and active test process trees when cancelled through the step shell", async () => {
    const workspace = makeWorkspace();
    const port = await getFreePort();
    const hostPidFile = join(workspace, "host.pid");
    const testPidFile = join(workspace, "test.pid");

    const hostScript = makeServerScript(workspace, "cancel-host.js", "ok", {
      pidFile: hostPidFile,
    });
    const longTestScript = writeScript(
      workspace,
      "cancel-test.js",
      `
require("node:fs").writeFileSync(${JSON.stringify(testPidFile)}, String(process.pid));
process.on("SIGTERM", () => {});
setInterval(() => {}, 1000);
`,
    );

    const runnerScript = join(__dirname, "run-sdk-host-apps.ts");
    // Mirror main()'s exit-1-on-failure behavior and launch via bash -e with
    // exec bun, matching the GitHub Actions step shell cancellation boundary.
    const driverScript = writeScript(
      workspace,
      "cancel-driver.ts",
      `
import { runSdkHostApps } from ${JSON.stringify(runnerScript)};

runSdkHostApps({
  combinations: [
    {
      suite: "suite-cancel",
      environment: "production",
      appRunCommand: ${JSON.stringify(`${JSON.stringify(process.execPath)} ${JSON.stringify(hostScript)}`)},
      appCwd: ${JSON.stringify(workspace)},
      appEnv: { PATH: process.env.PATH ?? "", CLIENT_PORT: ${JSON.stringify(String(port))} },
      port: ${port},
      testCommand: [${JSON.stringify(process.execPath)}, ${JSON.stringify(longTestScript)}],
      testEnv: { CLIENT_PORT: ${JSON.stringify(String(port))} },
    },
  ],
  workspaceDir: ${JSON.stringify(workspace)},
  quarantineFailuresFile: ${JSON.stringify(join(workspace, "quarantine.jsonl"))},
  attempt: 1,
  ciConductorTestSuite: "embedding-sdk-host-app",
  ciConductorDryRun: false,
  readyTimeoutMs: 5_000,
  pollIntervalMs: 30,
}).then((result) => {
  if (result.failedRuns.length > 0 || result.incomplete) {
    process.exit(1);
  }
});
`,
    );

    const stepScript = writeScript(
      workspace,
      "step.sh",
      `exec bun ${JSON.stringify(driverScript)}\n`,
    );
    const wrapper = spawn("bash", ["-e", stepScript], {
      cwd: workspace,
      stdio: "ignore",
    });
    const exitPromise = new Promise<{
      code: number | null;
      signal: NodeJS.Signals | null;
    }>((resolve, reject) => {
      wrapper.once("error", reject);
      wrapper.once("exit", (code, signal) => resolve({ code, signal }));
    });

    await waitForFile(testPidFile);
    const hostPid = Number(readFileSync(hostPidFile, "utf8"));
    const testPid = Number(readFileSync(testPidFile, "utf8"));
    orphanPids.push(hostPid, testPid);
    expect(isPidAlive(hostPid)).toBe(true);
    expect(isPidAlive(testPid)).toBe(true);
    expect(await isPortOpen(port)).toBe(true);

    wrapper.kill("SIGTERM");
    const exit = await exitPromise;

    expect(exit.code).toBe(143);
    expect(isPidAlive(hostPid)).toBe(false);
    expect(isPidAlive(testPid)).toBe(false);
    expect(await isPortOpen(port)).toBe(false);
  });

  it("stops the loop without launching later combinations when the target port is already busy", async () => {
    const workspace = makeWorkspace();
    const outputFile = join(workspace, "github-output.txt");
    const secondLaunchMarker = join(workspace, "second-launched.txt");
    const { server, url } = await startHttpServer((_req, res) => {
      res.writeHead(200);
      res.end("occupied");
    });
    servers.push(server);
    const busyPort = Number(new URL(url).port);
    const freePort = await getFreePort();

    const firstServerScript = makeServerScript(workspace, "first.js", "ok");
    const secondServerScript = makeServerScript(workspace, "second.js", "ok", {
      markerFile: secondLaunchMarker,
    });
    const passScript = writeScript(
      workspace,
      "pass.js",
      `${makeFinishedResultLine(0, 1)} process.exit(0);`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, busyPort, {
            suite: "suite-a",
            environment: "production",
            appScript: firstServerScript,
            testScript: passScript,
          }),
          makeCombo(workspace, freePort, {
            suite: "suite-b",
            environment: "production",
            appScript: secondServerScript,
            testScript: passScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 5_000,
        pollIntervalMs: 30,
      });

      expect(result.incomplete).toBe(true);
      expect(existsSync(secondLaunchMarker)).toBe(false);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  it("stops the loop after a readiness timeout when teardown fails to free the port", async () => {
    const workspace = makeWorkspace();
    const port1 = await getFreePort();
    const port2 = await getFreePort();
    const outputFile = join(workspace, "github-output.txt");
    const roguePidFile = join(workspace, "rogue.pid");
    const secondLaunchMarker = join(workspace, "second-launched.txt");

    // A detached daemon escapes the host app's process group and keeps port1
    // busy with HTTP 503, causing both readiness timeout and teardown failure.
    const rogueServerScript = writeScript(
      workspace,
      "rogue-503.js",
      `
const fs = require("node:fs");
const http = require("node:http");
fs.writeFileSync(${JSON.stringify(roguePidFile)}, String(process.pid));
const server = http.createServer((_req, res) => {
  res.writeHead(503);
  res.end("stuck");
});
server.listen(Number(process.env.CLIENT_PORT), "127.0.0.1");
`,
    );
    // Simulate an unowned process holding port1 (stripped of the runner's
    // process token) so teardown fails without killing unrelated port owners.
    const leakyHostScript = writeScript(
      workspace,
      "leaky-host.js",
      `
const { spawn } = require("node:child_process");
const child = spawn(process.execPath, [${JSON.stringify(rogueServerScript)}], {
  detached: true,
  stdio: "ignore",
  env: { PATH: process.env.PATH ?? "", CLIENT_PORT: process.env.CLIENT_PORT ?? "" },
});
child.unref();
setInterval(() => {}, 1000);
`,
    );
    const secondServerScript = makeServerScript(workspace, "second.js", "ok", {
      markerFile: secondLaunchMarker,
    });
    const passScript = writeScript(
      workspace,
      "pass.js",
      `${makeFinishedResultLine(0, 1)} process.exit(0);`,
    );

    const errorSpy = jest.spyOn(console, "error").mockImplementation(() => {});
    const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
    try {
      const result = await runSdkHostApps({
        combinations: [
          makeCombo(workspace, port1, {
            suite: "suite-leaky",
            environment: "production",
            appScript: leakyHostScript,
            testScript: passScript,
          }),
          makeCombo(workspace, port2, {
            suite: "suite-next",
            environment: "production",
            appScript: secondServerScript,
            testScript: passScript,
          }),
        ],
        workspaceDir: workspace,
        quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
        githubOutputPath: outputFile,
        attempt: 1,
        ciConductorTestSuite: "embedding-sdk-host-app",
        ciConductorDryRun: false,
        readyTimeoutMs: 250,
        pollIntervalMs: 30,
        termTimeoutMs: 150,
        killTimeoutMs: 150,
      });

      if (existsSync(roguePidFile)) {
        orphanPids.push(Number(readFileSync(roguePidFile, "utf8")));
      }

      expect(result.incomplete).toBe(true);
      expect(result.failedRuns).toEqual([
        "suite-leaky (production): launch failed",
        "suite-leaky (production): stop failed",
      ]);
      expect(existsSync(secondLaunchMarker)).toBe(false);
      expect(readFileSync(outputFile, "utf8")).toBe("incomplete=true\n");
    } finally {
      errorSpy.mockRestore();
      logSpy.mockRestore();
    }
  });

  describe("rerun deferred pass aggregation (attempt > 1)", () => {
    const startMockConductor = async () => {
      const requests: RecordedRequest[] = [];
      const { server, url } = await startHttpServer((req, res) => {
        let raw = "";
        req.setEncoding("utf8");
        req.on("data", (chunk: string) => {
          raw += chunk;
        });
        req.on("end", () => {
          const parsed: unknown = JSON.parse(raw);
          requests.push({
            headers: req.headers,
            body: parsed,
          });
          res.writeHead(200, { "Content-Type": "application/json" });
          res.end('{"ok":true}');
        });
      });
      servers.push(server);
      setEnv({
        CI_CONDUCTOR_BASE_URL: url,
        CI_CONDUCTOR_WEBHOOK_SECRET: "test-secret",
        REPO_ID: "42",
        GITHUB_RUN_ID: "1001",
        GITHUB_RUN_ATTEMPT: "2",
        JOB_ID: "2002",
        COMMIT_SHA: "deadbeef",
        TARGET_BRANCH: "master",
      });
      return { requests };
    };

    const writeOutcomeTestScript = (
      workspace: string,
      name: string,
      entries: Array<Record<string, unknown>>,
      exitCode: number,
    ) => {
      const totalFailed = entries.filter(
        (entry) => entry.status === "failure",
      ).length;
      const totalTests = Math.max(entries.length, 1);
      return writeScript(
        workspace,
        name,
        `
const fs = require("node:fs");
const entries = ${JSON.stringify(entries)};
if (process.env.CI_CONDUCTOR_DEFER_PASSES_FILE) {
  fs.appendFileSync(
    process.env.CI_CONDUCTOR_DEFER_PASSES_FILE,
    entries.map((entry) => JSON.stringify(entry)).join("\\n") + "\\n",
  );
}
for (const entry of entries) {
  if (entry.status === "failure") {
    fs.appendFileSync(
      process.env.QUARANTINE_FAILURES_FILE,
      JSON.stringify({
        test_name: entry.name,
        test_path: entry.path ?? null,
        file_path: entry.file ?? null,
      }) + "\\n",
    );
  }
}
${makeFinishedResultLine(totalFailed, totalTests)}
process.exit(${exitCode});
`,
      );
    };

    it("does not report a persistent failure or flake as passed when another variant passes, while reporting unanimous passes", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const specFile = "e2e/test-host-app/shared/compatibility.cy.spec.ts";
      const suitePath = "Embedding SDK: shared Host Apps compatibility tests";

      const variant1Fail = writeOutcomeTestScript(
        workspace,
        "v1-fail.js",
        [
          {
            name: "still broken",
            path: suitePath,
            file: specFile,
            status: "failure",
            message: "boom",
          },
          {
            name: "flaked in v1",
            path: suitePath,
            file: specFile,
            status: "flake",
            message: null,
          },
          {
            name: "genuinely recovered",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
        ],
        1,
      );
      const variant2Pass = writeOutcomeTestScript(
        workspace,
        "v2-pass.js",
        [
          {
            name: "still broken",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
          {
            name: "flaked in v1",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
          {
            name: "genuinely recovered",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant1Fail,
            }),
            makeCombo(workspace, port, {
              suite: "next-15-app-router-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant2Pass,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(false);
        expect(requests).toHaveLength(1);
        expect(requests[0].headers["x-internal-secret"]).toBe("test-secret");
        expect(requests[0].body).toMatchObject({
          test_suite: "embedding-sdk-host-app",
          attempt: 2,
          sha: "deadbeef",
        });
        expect(parseBodyTests(requests[0].body)).toEqual([
          { name: "genuinely recovered", status: "passed" },
        ]);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("does not count a spec as recovered when another variant reported nothing for that spec", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const variant1OtherSpec = writeOutcomeTestScript(
        workspace,
        "v1-other-spec.js",
        [
          {
            name: "unrelated test",
            path: "other suite",
            file: "e2e/test-host-app/shared/other.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );
      const variant2CompatSpec = writeOutcomeTestScript(
        workspace,
        "v2-compat-spec.js",
        [
          {
            name: "compat test",
            path: "Embedding SDK: shared Host Apps compatibility tests",
            file: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant1OtherSpec,
            }),
            makeCombo(workspace, port, {
              suite: "next-15-app-router-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant2CompatSpec,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(requests).toHaveLength(0);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("does not report a test as passed when another variant skipped it after an earlier hook failure", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const specFile = "e2e/test-host-app/shared/compatibility.cy.spec.ts";
      const suitePath = "Embedding SDK: shared Host Apps compatibility tests";

      // Variant 1 fails test 1 in beforeEach so test 2 never runs.
      const variant1HookFail = writeOutcomeTestScript(
        workspace,
        "v1-hook-fail.js",
        [
          {
            name: "test 1",
            path: suitePath,
            file: specFile,
            status: "failure",
            message: "beforeEach boom",
          },
        ],
        1,
      );
      const variant2PassAll = writeOutcomeTestScript(
        workspace,
        "v2-pass-all.js",
        [
          {
            name: "test 1",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
          {
            name: "test 2",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant1HookFail,
            }),
            makeCombo(workspace, port, {
              suite: "next-15-app-router-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant2PassAll,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(requests).toHaveLength(0);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("POSTs one deduplicated recovery batch when all variants pass cleanly on rerun", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const specFile = "e2e/test-host-app/shared/compatibility.cy.spec.ts";
      const suitePath = "Embedding SDK: shared Host Apps compatibility tests";
      const passScript = writeOutcomeTestScript(
        workspace,
        "pass-both.js",
        [
          {
            name: "test 1",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
          {
            name: "test 2",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: passScript,
            }),
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "development",
              appScript: serverScript,
              testScript: passScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(false);
        expect(result.failedRuns).toEqual([]);
        expect(requests).toHaveLength(1);
        expect(parseBodyTests(requests[0].body)).toEqual([
          { name: "test 1", status: "passed" },
          { name: "test 2", status: "passed" },
        ]);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("logs run context and sends no HTTP POST in dry-run mode", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");
      const passScript = writeOutcomeTestScript(
        workspace,
        "pass-dry-run.js",
        [
          {
            name: "test 1",
            path: "suite",
            file: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: passScript,
            }),
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "development",
              appScript: serverScript,
              testScript: passScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: true,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(requests).toHaveLength(0);
        expect(logSpy).toHaveBeenCalledWith(
          expect.stringContaining("dry run"),
          expect.stringContaining('"test_suite":"embedding-sdk-host-app"'),
        );
      } finally {
        logSpy.mockRestore();
      }
    });

    it("sends no HTTP POST when CI Conductor is disabled (missing base URL)", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      setEnv({ CI_CONDUCTOR_BASE_URL: undefined });
      const serverScript = makeServerScript(workspace, "server.js", "ok");
      const passScript = writeOutcomeTestScript(
        workspace,
        "pass-no-url.js",
        [
          {
            name: "test 1",
            path: "suite",
            file: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: passScript,
            }),
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "development",
              appScript: serverScript,
              testScript: passScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(requests).toHaveLength(0);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("skips deferred pass reporting when a rerun has a mid-spec crash (missing CYPRESS_RESULT_FILE)", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const specFile = "e2e/test-host-app/shared/compatibility.cy.spec.ts";
      const suitePath = "Embedding SDK: shared Host Apps compatibility tests";
      const crashedMidSpecScript = writeScript(
        workspace,
        "v1-spec-crash.js",
        `
const fs = require("node:fs");
fs.appendFileSync(
  process.env.CI_CONDUCTOR_DEFER_PASSES_FILE,
  JSON.stringify({ name: "crashed test", path: ${JSON.stringify(suitePath)}, file: ${JSON.stringify(specFile)}, status: "failure", message: "browser crashed" }) + "\\n" +
  JSON.stringify({ name: "passed before crash", path: ${JSON.stringify(suitePath)}, file: ${JSON.stringify(specFile)}, status: "passed", message: null }) + "\\n",
);
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "crashed test", test_path: ${JSON.stringify(suitePath)}, file_path: ${JSON.stringify(specFile)} }) + "\\n",
);
process.exit(1);
`,
      );
      const variant2Pass = writeOutcomeTestScript(
        workspace,
        "v2-pass-after-crash.js",
        [
          {
            name: "crashed test",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
          {
            name: "passed before crash",
            path: suitePath,
            file: specFile,
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: crashedMidSpecScript,
            }),
            makeCombo(workspace, port, {
              suite: "next-15-app-router-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: variant2Pass,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(true);
        expect(requests).toHaveLength(0);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("defers passes on singleton reruns so a mid-spec crash sends no recovery POST", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const specFile =
        "e2e/test-host-app/data-apps/data-apps-preview.cy.spec.ts";
      const crashedSingletonScript = writeScript(
        workspace,
        "singleton-spec-crash.js",
        `
const fs = require("node:fs");
if (!process.env.CI_CONDUCTOR_DEFER_PASSES_FILE) {
  throw new Error("Expected CI_CONDUCTOR_DEFER_PASSES_FILE on singleton rerun");
}
fs.appendFileSync(
  process.env.CI_CONDUCTOR_DEFER_PASSES_FILE,
  JSON.stringify({ name: "passed before crash", path: "data-app", file: ${JSON.stringify(specFile)}, status: "passed", message: null }) + "\\n" +
  JSON.stringify({ name: "crashed test", path: "data-app", file: ${JSON.stringify(specFile)}, status: "failure", message: "browser crashed" }) + "\\n",
);
fs.appendFileSync(
  process.env.QUARANTINE_FAILURES_FILE,
  JSON.stringify({ test_name: "crashed test", test_path: "data-app", file_path: ${JSON.stringify(specFile)} }) + "\\n",
);
process.exit(1);
`,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-data-app-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: crashedSingletonScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(true);
        expect(requests).toHaveLength(0);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("POSTs deferred passes when a singleton rerun completes cleanly", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");

      const passSingletonScript = writeOutcomeTestScript(
        workspace,
        "singleton-pass.js",
        [
          {
            name: "data-app test",
            path: "data-app",
            file: "e2e/test-host-app/data-apps/data-apps-preview.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-data-app-host-app-e2e",
              environment: "production",
              appScript: serverScript,
              testScript: passSingletonScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(false);
        expect(requests).toHaveLength(1);
        expect(parseBodyTests(requests[0].body)).toEqual([
          { name: "data-app test", status: "passed" },
        ]);
      } finally {
        logSpy.mockRestore();
      }
    });

    it("skips deferred pass reporting when the rerun is incomplete", async () => {
      const workspace = makeWorkspace();
      const port = await getFreePort();
      const { requests } = await startMockConductor();
      const serverScript = makeServerScript(workspace, "server.js", "ok");
      const crashScript = writeScript(
        workspace,
        "crash.js",
        "process.exit(1);",
      );
      const passScript = writeOutcomeTestScript(
        workspace,
        "pass-one.js",
        [
          {
            name: "test 1",
            path: "suite",
            file: "e2e/test-host-app/shared/compatibility.cy.spec.ts",
            status: "passed",
            message: null,
          },
        ],
        0,
      );

      const errorSpy = jest
        .spyOn(console, "error")
        .mockImplementation(() => {});
      const logSpy = jest.spyOn(console, "log").mockImplementation(() => {});
      try {
        const result = await runSdkHostApps({
          combinations: [
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "production",
              appScript: crashScript,
              testScript: passScript,
            }),
            makeCombo(workspace, port, {
              suite: "vite-6-host-app-e2e",
              environment: "development",
              appScript: serverScript,
              testScript: passScript,
            }),
          ],
          workspaceDir: workspace,
          quarantineFailuresFile: join(workspace, "quarantine.jsonl"),
          attempt: 2,
          ciConductorTestSuite: "embedding-sdk-host-app",
          ciConductorDryRun: false,
          readyTimeoutMs: 5_000,
          pollIntervalMs: 30,
        });

        expect(result.incomplete).toBe(true);
        expect(requests).toHaveLength(0);
      } finally {
        errorSpy.mockRestore();
        logSpy.mockRestore();
      }
    });
  });
});

describe("cypress-node-js-runner result file contract", () => {
  const tempDirs: string[] = [];

  afterEach(() => {
    delete process.env.CYPRESS_RESULT_FILE;
    jest.resetModules();
    while (tempDirs.length > 0) {
      rmSync(tempDirs.pop()!, { recursive: true, force: true });
    }
  });

  const loadRunner = async (runResult: {
    status?: "failed" | "finished";
    message?: string;
    totalFailed?: number;
    totalTests?: number;
    runs?: Array<{ error?: string | null }>;
  }) => {
    jest.resetModules();
    jest.doMock("cypress", () => ({
      run: jest.fn().mockResolvedValue(runResult),
      open: jest.fn(),
    }));
    const mod = await import("../../e2e/runner/cypress-node-js-runner");
    return mod.default;
  };

  it("writes CYPRESS_RESULT_FILE on a completed run with assertion failures before throwing", async () => {
    const dir = mkdtempSync(join(tmpdir(), "cypress-runner-result-"));
    tempDirs.push(dir);
    const resultFile = join(dir, "result.json");
    process.env.CYPRESS_RESULT_FILE = resultFile;

    const runCypress = await loadRunner({
      totalFailed: 1,
      totalTests: 4,
      runs: [{ error: null }],
    });
    await expect(runCypress({})).rejects.toThrow("1 test(s) failed");

    const written: unknown = JSON.parse(readFileSync(resultFile, "utf8"));
    expect(written).toEqual({
      status: "finished",
      totalFailed: 1,
      totalTests: 4,
    });
  });

  it("does not write CYPRESS_RESULT_FILE when Cypress finishes with a per-spec crash error", async () => {
    const dir = mkdtempSync(join(tmpdir(), "cypress-runner-spec-crash-"));
    tempDirs.push(dir);
    const resultFile = join(dir, "result.json");
    process.env.CYPRESS_RESULT_FILE = resultFile;

    const runCypress = await loadRunner({
      status: "finished",
      totalFailed: 1,
      totalTests: 1,
      runs: [{ error: "The browser crashed unexpectedly" }],
    });
    await expect(runCypress({})).rejects.toThrow("1 test(s) failed");
    expect(existsSync(resultFile)).toBe(false);
  });

  it("does not write CYPRESS_RESULT_FILE when Cypress fails to run", async () => {
    const dir = mkdtempSync(join(tmpdir(), "cypress-runner-failed-"));
    tempDirs.push(dir);
    const resultFile = join(dir, "result.json");
    process.env.CYPRESS_RESULT_FILE = resultFile;

    const runCypress = await loadRunner({
      status: "failed",
      message: "browser crashed",
    });
    await expect(runCypress({})).rejects.toThrow("Cypress failed to run");
    expect(existsSync(resultFile)).toBe(false);
  });
});

describe("buildCombinationsFromEnv", () => {
  it("resolves the exact workflow matrix groups without leaking CI secrets", () => {
    const repoRoot = join(__dirname, "..", "..");
    const workflowRaw = readFileSync(
      join(
        repoRoot,
        ".github/workflows/embedding-sdk-host-sample-apps-tests.yml",
      ),
      "utf8",
    );
    // js-yaml returns unknown, and this workflow defines static matrix groups.
    const workflow = load(workflowRaw) as {
      jobs: {
        "e2e-host-apps-tests": {
          strategy: {
            matrix: {
              group: Array<{
                name: string;
                suites: string;
                environments: string;
              }>;
            };
          };
          steps: Array<{
            name?: string;
            run?: string;
            with?: { path?: string };
          }>;
        };
      };
    };

    const job = workflow.jobs["e2e-host-apps-tests"];
    const groups = job.strategy.matrix.group;
    expect(groups.map((g) => g.name)).toEqual(["standard", "data-app"]);

    const standard = buildCombinationsFromEnv(repoRoot, {
      PATH: "/usr/bin",
      GITHUB_TOKEN: "secret-token",
      CI_CONDUCTOR_WEBHOOK_SECRET: "secret-webhook",
      HOST_APP_SUITES: groups[0].suites,
      HOST_APP_ENVIRONMENTS: groups[0].environments,
    });
    expect(standard.map((c) => [c.suite, c.environment])).toEqual([
      ["vite-6-host-app-e2e", "production"],
      ["vite-6-host-app-e2e", "development"],
      ["next-15-app-router-host-app-e2e", "production"],
      ["next-15-app-router-host-app-e2e", "development"],
      ["next-15-pages-router-host-app-e2e", "production"],
      ["next-15-pages-router-host-app-e2e", "development"],
      ["angular-20-host-app-e2e", "production"],
      ["angular-20-host-app-e2e", "development"],
    ]);
    for (const combo of standard) {
      expect(existsSync(combo.appCwd)).toBe(true);
      expect(combo.appEnv.WATCH).toBe(
        combo.environment === "development" ? "true" : "false",
      );
      expect(combo.appEnv).not.toHaveProperty("GITHUB_TOKEN");
      expect(combo.appEnv).not.toHaveProperty("CI_CONDUCTOR_WEBHOOK_SECRET");
    }

    const dataApp = buildCombinationsFromEnv(repoRoot, {
      PATH: "/usr/bin",
      HOST_APP_SUITES: groups[1].suites,
      HOST_APP_ENVIRONMENTS: groups[1].environments,
    });
    expect(dataApp.map((c) => [c.suite, c.environment])).toEqual([
      ["vite-6-data-app-host-app-e2e", "production"],
    ]);
    expect(existsSync(dataApp[0].appCwd)).toBe(true);

    const runStep = job.steps.find(
      (step) => step.name === "Run Host App e2e suites",
    );
    expect(runStep?.run?.trim()).toBe(
      "exec bun .github/scripts/run-sdk-host-apps.ts",
    );

    const uploadStep = job.steps.find(
      (step) => step.name === "Upload Cypress Artifacts upon failure",
    );
    const uploadPaths = (uploadStep?.with?.path ?? "")
      .split("\n")
      .map((line) => line.trim())
      .filter(Boolean);
    expect(uploadPaths).toEqual([
      "./cypress-artifacts",
      "./cypress-artifacts-fallback",
      "./cypress",
    ]);
  });
});
