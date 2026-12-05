import { type ChildProcess, spawn } from "node:child_process";
import path from "node:path";

import { REPO_ROOT } from "./data-app-fixture-paths.mjs";

const BACKEND_DIR = path.join(
  REPO_ROOT,
  "e2e/support/http-actions-test-backend",
);
const PORT = 4600;
const START_TIMEOUT_MS = 10_000;
// What `src/server.ts` prints once it listens.
const LISTENING_MESSAGE = "test backend on";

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

  const child = spawn(process.execPath, ["src/server.ts"], {
    cwd: BACKEND_DIR,
    env: {
      ...process.env,
      PORT: String(PORT),
      JWT_SHARED_SECRET: jwtSharedSecret,
    },
    stdio: ["ignore", "pipe", "inherit"],
  });
  backend = child;

  await new Promise<void>((resolve, reject) => {
    const timer = setTimeout(
      () =>
        reject(
          new Error(
            `The HTTP actions test backend didn't listen on port ${PORT} within ${START_TIMEOUT_MS} ms`,
          ),
        ),
      START_TIMEOUT_MS,
    );
    const fail = (error: Error) => {
      clearTimeout(timer);
      reject(error);
    };

    child.stdout?.setEncoding("utf8");
    child.stdout?.on("data", (chunk: string) => {
      process.stdout.write(chunk);
      if (chunk.includes(LISTENING_MESSAGE)) {
        clearTimeout(timer);
        resolve();
      }
    });
    child.once("error", fail);
    child.once("exit", (code) =>
      fail(
        new Error(
          `The HTTP actions test backend exited with code ${code} before it listened on port ${PORT}; is the port in use?`,
        ),
      ),
    );
  });

  return null;
}

export function stopHttpActionsTestBackend(): Promise<null> {
  const child = backend;
  backend = null;

  if (child === null || child.exitCode !== null || child.signalCode !== null) {
    return Promise.resolve(null);
  }

  return new Promise((resolve) => {
    child.once("exit", () => resolve(null));
    child.kill("SIGTERM");
  });
}
