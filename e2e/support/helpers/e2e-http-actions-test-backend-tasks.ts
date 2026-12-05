import { type ChildProcess, spawn } from "node:child_process";
import { once } from "node:events";
import path from "node:path";

import { REPO_ROOT } from "./data-app-fixture-paths.mjs";

const PORT = 4600;
const START_TIMEOUT_MS = 10_000;

let backend: ChildProcess | null = null;

/**
 * Starts the fake third-party backend that HTTP actions call, on port 4600 with
 * an empty request log. It waits for the backend's own message that it listens,
 * so another server already on the port fails the start instead of answering
 * in its place.
 */
export async function startHttpActionsTestBackend({
  jwtSharedSecret,
}: {
  jwtSharedSecret: string;
}): Promise<null> {
  await stopHttpActionsTestBackend();
  const child = spawn(process.execPath, ["server.ts"], {
    cwd: path.join(REPO_ROOT, "e2e/support/http-actions-test-backend"),
    env: {
      ...process.env,
      PORT: String(PORT),
      JWT_SHARED_SECRET: jwtSharedSecret,
    },
    stdio: ["ignore", "pipe", "inherit"],
  });
  backend = child;

  await new Promise<void>((resolve, reject) => {
    const fail = (message: string) => {
      clearTimeout(timer);
      reject(new Error(`The HTTP actions test backend ${message}`));
    };
    const timer = setTimeout(
      () => fail(`didn't listen on port ${PORT} within ${START_TIMEOUT_MS} ms`),
      START_TIMEOUT_MS,
    );
    child.stdout?.setEncoding("utf8").on("data", (chunk: string) => {
      process.stdout.write(chunk);
      if (chunk.includes("test backend on")) {
        clearTimeout(timer);
        resolve();
      }
    });
    child.once("exit", (code) =>
      fail(
        `exited with code ${code} before it listened on port ${PORT}; is the port in use?`,
      ),
    );
  });
  return null;
}

export async function stopHttpActionsTestBackend(): Promise<null> {
  const child = backend;
  backend = null;
  if (child !== null && child.exitCode === null && child.signalCode === null) {
    const exited = once(child, "exit");
    child.kill("SIGTERM");
    await exited;
  }
  return null;
}
