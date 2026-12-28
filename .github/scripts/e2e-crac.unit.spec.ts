import { type ChildProcess, execFileSync, spawn } from "child_process";
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  utimesSync,
  writeFileSync,
} from "fs";
import { createServer } from "net";
import { tmpdir } from "os";
import { join } from "path";

import { load } from "js-yaml";

const SCRIPT = join(__dirname, "e2e-crac.sh");

// Stands in for the JDK, so that these tests check the job script alone: which processes and files it leaves, and what
// it reports. Like the real one, the original process serves requests, makes the image when it reads a line, and is
// killed. A copy serves requests on the port that it was given.
const FAKE_JAVA = `#!/usr/bin/env node
const fs = require("fs");
const http = require("http");
const option = (name) =>
  process.argv.find((arg) => arg.startsWith(name + "="))?.slice(name.length + 1);
const log = (line) => fs.appendFileSync(process.env.FAKE_LOG, line + "\\n");
const serve = (port, name) =>
  http.createServer((request, response) => {
    log(name + " " + request.method + " " + request.url);
    response.statusCode = name === "copy" && request.url.includes(process.env.FAKE_BROKEN_URL || "?") ? 500 : 200;
    response.end('{"status":"ok","id":"session"}');
  }).listen(port, "localhost");

const newImage = option("-XX:CRaCCheckpointTo");
const image = option("-XX:CRaCRestoreFrom");
if (newImage) {
  serve(process.env.MB_JETTY_PORT, "original");
  process.stdin.once("data", () => {
    if (process.env.FAKE_CHECKPOINT === "fails") {
      console.error("[crac] The checkpoint or restore failed: open-file.txt");
      process.exit(1);
    }
    if (process.env.FAKE_CHECKPOINT === "hangs") {
      return;
    }
    fs.mkdirSync(newImage);
    fs.writeFileSync(newImage + "/memory", "a secret");
    process.kill(process.pid, "SIGKILL");
  });
} else if (image) {
  if (process.env.FAKE_RESTORE === "fails" || !fs.existsSync(image + "/memory")) {
    console.error("[crac] cannot restore");
    process.exit(1);
  }
  log("sample database " + (fs.statSync("plugins/sample-database.db.mv.db").mode & 0o222 ? "writable" : "read-only"));
  if (process.env.FAKE_RESTORE === "hangs") {
    setInterval(() => {}, 1000);
  } else {
    serve(/:port (\\d+)/.exec(process.env.METABASE_CRAC_COPY)[1], "copy");
  }
}
`;

const JAR_TIME = new Date("2026-01-02T03:04:06");

const freePort = () =>
  new Promise<number>((resolve, reject) => {
    const server = createServer().on("error", reject);
    server.listen(0, "localhost", () => {
      const address = server.address();
      server.close(() =>
        typeof address === "object" && address
          ? resolve(address.port)
          : reject(new Error("no port")),
      );
    });
  });

type Step = { uses?: string; run?: string; if?: string };

describe("the E2E shard's workflow", () => {
  it("deletes the image, also when cancelled, before anything is uploaded or cached", () => {
    // js-yaml returns `unknown`; this is the slice of the workflow schema read here.
    const workflow = load(
      readFileSync(join(__dirname, "../workflows/e2e-test.yml"), "utf8"),
    ) as { jobs: { "e2e-tests": { steps: Step[] } } };
    const { steps } = workflow.jobs["e2e-tests"];
    const indexOf = (text: string) =>
      steps.findIndex(({ run }) => run?.includes(text));

    const making = indexOf("exec .github/scripts/e2e-crac.sh run");
    const cleaning = indexOf("e2e-crac.sh clean");
    expect(making).toBeGreaterThan(-1);
    expect(cleaning).toBeGreaterThan(making);
    expect(steps[cleaning].if).toContain("always()");
    const uploads = steps.flatMap(({ uses }, index) =>
      uses?.includes("upload-artifact") ? [index] : [],
    );
    expect(uploads.length).toBeGreaterThan(0);
    expect(Math.min(...uploads)).toBeGreaterThan(cleaning);
  });
});

describe("e2e-crac.sh", () => {
  let dir: string;
  let env: Record<string, string>;
  let running: ChildProcess[];

  const path = (...names: string[]) => join(dir, ...names);
  const read = (...names: string[]) =>
    existsSync(path(...names)) ? readFileSync(path(...names), "utf8") : "";

  beforeEach(async () => {
    dir = mkdtempSync(join(tmpdir(), "e2e-crac-"));
    running = [];
    [
      "jdk/bin",
      "runner-temp",
      "plugins",
      "logs",
      "e2e/snapshots",
      "target/uberjar",
    ].forEach((name) => mkdirSync(path(name), { recursive: true }));
    writeFileSync(path("sample-database.db.mv.db"), "as in the jar");
    utimesSync(path("sample-database.db.mv.db"), JAR_TIME, JAR_TIME);
    execFileSync(
      "python3",
      ["-m", "zipfile", "-c", "target/uberjar/metabase.jar"].concat(
        "sample-database.db.mv.db",
      ),
      { cwd: dir },
    );
    writeFileSync(path("jdk/bin/java"), FAKE_JAVA);
    chmodSync(path("jdk/bin/java"), 0o755);
    // called as: jar --extract --file <jar> --dir <directory> <name>
    writeFileSync(
      path("jdk/bin/jar"),
      '#!/bin/sh\nunzip -oq "$3" "$6" -d "$5"',
    );
    chmodSync(path("jdk/bin/jar"), 0o755);
    writeFileSync(path("plugins/sample-database.db.mv.db"), "used");
    writeFileSync(path("logs/test.log"), "from the original\n");
    writeFileSync(path("e2e/snapshots/default.sql"), "");
    env = {
      PATH: `${path("jdk/bin")}:${process.env.PATH}`,
      NODE_ENV: "test",
      HOME: dir,
      CI: "true",
      JAVA_HOME: path("jdk"),
      MB_JETTY_PORT: String(await freePort()),
      RUNNER_TEMP: path("runner-temp"),
      GITHUB_OUTPUT: path("output"),
      GITHUB_STEP_SUMMARY: path("summary"),
      FAKE_LOG: path("requests"),
      // the runner of the specs refuses to start without one
      CYPRESS_MB_ALL_FEATURES_TOKEN: "token",
      // Names every process of this test, whoever its parent is.
      E2E_CRAC_TEST: dir,
    };
  });

  const start = (args: string[], extraEnv = {}) => {
    const child = spawn(SCRIPT, args, {
      cwd: dir,
      env: { ...env, ...extraEnv },
      stdio: ["ignore", "pipe", "pipe"],
    });
    running.push(child);
    let output = "";
    child.stdout.on("data", (data) => (output += data));
    child.stderr.on("data", (data) => (output += data));
    const done = new Promise<{ code: number | null; output: string }>(
      (resolve) => child.on("close", (code) => resolve({ code, output })),
    );
    return { child, done };
  };

  const run = (args: string[], extraEnv = {}) => start(args, extraEnv).done;

  const expectStarted = async (extraEnv = {}) => {
    const { code, output } = await run(["start"], extraEnv);
    expect({ code, output }).toEqual({ code: 0, output });
  };

  const leftProcesses = () =>
    readdirSync("/proc").filter((pid) => {
      try {
        return (
          /^\d+$/.test(pid) &&
          readFileSync(`/proc/${pid}/environ`, "utf8").includes(
            `E2E_CRAC_TEST=${dir}`,
          )
        );
      } catch {
        return false;
      }
    });

  const expectNothingLeft = () => {
    expect(leftProcesses()).toEqual([]);
    expect(readdirSync(path("runner-temp"))).toEqual([]);
  };

  afterEach(() => {
    leftProcesses().forEach((pid) => {
      try {
        process.kill(Number(pid), "SIGKILL");
      } catch {
        // it has exited
      }
    });
    rmSync(dir, { recursive: true, force: true });
  });

  it("runs the command against a restored copy, and leaves no process and no image", async () => {
    await expectStarted();
    const { code, output } = await run([
      "run",
      "bash",
      "-c",
      'curl -s "localhost:$MB_JETTY_PORT/from-specs" && ls -d "$RUNNER_TEMP"/*/image && echo from specs >> logs/test.log',
    ]);
    expect({ code, output }).toMatchObject({ code: 0 });
    expect(read("requests")).toContain("copy GET /from-specs");
    expect(output).toContain("/image\n");
    expect(read("output")).not.toContain("incomplete");
    expectNothingLeft();
  });

  it("loads the default snapshot, makes the sample database read-only, and separates the logs", async () => {
    await expectStarted();
    await run(["run", "bash", "-c", "echo from the copy >> logs/test.log"]);
    expect(read("requests")).toContain(
      "original POST /api/testing/restore/default\nsample database read-only\n",
    );
    // Metabase extracts the file again, and makes it writable, if it has another time than the one in the jar.
    expect(statSync(path("plugins/sample-database.db.mv.db")).mtime).toEqual(
      JAR_TIME,
    );
    expect(read("logs/test.log")).toBe("from the copy\n");
    expect(read("logs/before-checkpoint.log")).toBe("from the original\n");
  });

  it("fails with the exit code of the specs, and is then not incomplete", async () => {
    await expectStarted();
    expect(await run(["run", "bash", "-c", "exit 7"])).toMatchObject({
      code: 7,
    });
    expect(read("output")).not.toContain("incomplete");
    expectNothingLeft();
  });

  it.each([
    [{ FAKE_CHECKPOINT: "fails" }, "Metabase made no image", "open-file.txt"],
    [
      { FAKE_CHECKPOINT: "hangs", CRAC_CHECKPOINT_LIMIT: "1" },
      "Metabase made no image within 1 seconds",
      "",
    ],
    [{ FAKE_RESTORE: "fails" }, "Copy 1 exited before", "cannot restore"],
    [
      { FAKE_RESTORE: "hangs", CRAC_RESTORE_LIMIT: "1" },
      "Copy 1 did not answer a request within 1 seconds",
      "",
    ],
  ])(
    "reports an incomplete run without running the specs: %j",
    async (extraEnv, error, detail) => {
      await expectStarted(extraEnv);
      const { code, output } = await run(
        ["run", "bash", "-c", "echo the specs ran"],
        extraEnv,
      );
      expect(code).toBe(1);
      expect(output).toContain(`::error::CRaC: ${error}`);
      expect(output).toContain(detail);
      expect(output).not.toContain("the specs ran");
      expect(read("output")).toContain("incomplete=true\n");
      expectNothingLeft();
    },
  );

  it("stops the specs at once if the copy exits, and is then incomplete", async () => {
    await expectStarted();
    const { code, output } = await run([
      "run",
      "bash",
      "-c",
      'kill -KILL "$(cat "$RUNNER_TEMP"/*/copy.pid)"; sleep 300',
    ]);
    expect(code).toBe(1);
    expect(output).toContain(
      "::error::CRaC: The copy exited while the specs ran (exit code 137",
    );
    expect(read("output")).toContain("incomplete=true\n");
    expectNothingLeft();
  });

  it("is incomplete if the specs take too long", async () => {
    await expectStarted();
    const { code, output } = await run(["run", "sleep", "300"], {
      CRAC_SPECS_LIMIT: "1s",
    });
    expect(code).toBe(1);
    expect(output).toContain("The specs did not finish within 1s");
    expect(read("output")).toContain("incomplete=true\n");
    expectNothingLeft();
  });

  it.each(["SIGINT", "SIGTERM"] as const)(
    "leaves nothing after %s, not even a process with a group of its own",
    async (signal) => {
      await expectStarted();
      const { child, done } = start([
        "run",
        "bash",
        "-c",
        // the second one hides its environment, as Chrome does
        "setsid sleep 300 & setsid env -i sleep 300.$PPID$$ >/dev/null 2>&1 & echo 300.$PPID$$ > hidden; touch specs-run; wait",
      ]);
      while (!existsSync(path("specs-run"))) {
        await new Promise((resolve) => setTimeout(resolve, 20));
      }
      child.kill(signal);
      expect((await done).code).toBe(signal === "SIGINT" ? 130 : 143);
      const hidden = read("hidden").trim();
      expect(hidden).not.toBe("");
      expect(
        execFileSync("ps", ["-eo", "stat,args"], { encoding: "utf8" })
          .split("\n")
          .filter((line) => !line.startsWith("Z") && line.includes(hidden)),
      ).toEqual([]);
      expectNothingLeft();
    },
  );

  it("cleans up what a killed run left, and has nothing to do after that", async () => {
    await expectStarted();
    const { child, done } = start([
      "run",
      "bash",
      "-c",
      "touch specs-run; sleep 300",
    ]);
    while (!existsSync(path("specs-run"))) {
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    child.kill("SIGKILL");
    // the specs, which are still running, hold its output open
    expect(existsSync(path("runner-temp/crac-e2e/image"))).toBe(true);
    expect(await run(["clean"])).toMatchObject({ code: 0 });
    await done;
    expectNothingLeft();
    expect(await run(["clean"])).toMatchObject({ code: 0 });
  });

  it("measures both kinds of reset, before and after the specs", async () => {
    await expectStarted();
    const { code } = await run(["run", "true"], { CRAC_RESET_ROUNDS: "2" });
    expect(code).toBe(0);
    const summary = read("summary");
    expect(summary).toMatch(/Suspend and checkpoint: \d+ ms\. Image: \d+ MB/);
    expect(summary).toMatch(/Peak memory of the copy: \d+ MB/);
    // the original must not be the one that answers
    expect(read("requests")).toContain(
      "copy POST /api/testing/restore/default",
    );
    expect(summary).toMatch(
      /\| Reload in a new copy \| \d+ \| \d+ \| \d+, \d+ \|/,
    );
    expect(summary).toMatch(/\| Replace the copy \| \d+ \| \d+ \| \d+, \d+ \|/);
    expect(summary).toMatch(
      /\| Reload in the copy that ran the specs \| \d+ \| \d+ \| \d+, \d+ \|/,
    );
    expectNothingLeft();
  });

  it.each(["restore/default", "api/dataset"])(
    "is incomplete if %s does not work in a copy when it is measured",
    async (FAKE_BROKEN_URL) => {
      await expectStarted();
      const { code } = await run(["run", "true"], {
        CRAC_RESET_ROUNDS: "1",
        FAKE_BROKEN_URL,
      });
      expect(code).toBe(1);
      expect(read("output")).toContain("incomplete=true\n");
      expectNothingLeft();
    },
  );
});
