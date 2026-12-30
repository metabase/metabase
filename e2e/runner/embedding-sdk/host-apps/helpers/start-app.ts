import { spawn } from "node:child_process";
import { writeFileSync } from "node:fs";

import { shell } from "../../../cypress-runner-utils";
import { waitForHealth } from "../../shared/helpers/wait-for-health";

export async function startApp({
  cwd,
  env,
  appRunCommand,
  appDownCommand,
}: {
  cwd: string;
  env: Record<string, string | number>;
  appRunCommand: string;
  appDownCommand: string;
}) {
  console.log("Starting app in background...");

  // Keep the same secret-isolated env as cypress-runner-utils.shell so host-app
  // npm scripts never inherit CI tokens or webhook secrets.
  const spawnEnv: NodeJS.ProcessEnv = {
    PATH: process.env.PATH,
    ...Object.fromEntries(
      Object.entries(env).map(([key, value]) => [key, String(value)]),
    ),
  };
  const child = spawn(appRunCommand, {
    shell: true,
    detached: true,
    stdio: "inherit",
    cwd,
    env: spawnEnv,
  });

  if (process.env.HOST_APP_PID_FILE && child.pid !== undefined) {
    writeFileSync(process.env.HOST_APP_PID_FILE, String(child.pid));
  }

  const controller = new AbortController();
  const onEarlyExit = () => controller.abort();
  child.once("exit", onEarlyExit);
  child.once("error", onEarlyExit);

  try {
    await waitForHealth(
      `http://localhost:${env.CLIENT_PORT}`,
      "Host App",
      controller.signal,
    );
    child.off("exit", onEarlyExit);
    child.off("error", onEarlyExit);
    child.unref();
  } catch (error) {
    if (child.pid !== undefined) {
      try {
        process.kill(-child.pid, "SIGKILL");
      } catch {}
    }
    try {
      shell(appDownCommand, { cwd, env });
    } catch {}
    throw error;
  }
}
