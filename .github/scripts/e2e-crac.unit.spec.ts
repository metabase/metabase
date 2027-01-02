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
let locale = "en";
const serve = (port, name) =>
  http.createServer((request, response) => {
    log(name + " " + request.method + " " + request.url);
    const broken = (kind) =>
      name === "copy" && request.url.includes(process.env["FAKE_" + kind] || "?");
    const [, action, snapshot] = /testing\\/(snapshot|restore)\\/(\\w+)/.exec(request.url) || [];
    if (request.method === "PUT") {
      locale = "fr";
    } else if (action === "snapshot") {
      fs.writeFileSync("e2e/snapshots/" + snapshot + ".sql", locale);
    } else if (action && !broken("USELESS_URL")) {
      locale = fs.readFileSync("e2e/snapshots/" + snapshot + ".sql", "utf8");
    }
    response.statusCode = broken("BROKEN_URL") ? 500 : 200;
    response.end(JSON.stringify({ status: "ok", "site-locale": locale, rows: [[18760]] }));
  }).listen(port, "localhost");

if (process.argv.includes("-XX:+PrintFlagsFinal")) {
  console.log("ccstr CRaCEngine = " + (process.env.FAKE_ENGINE || "warp") + " {product}");
  process.exit(0);
}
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
    const logDir = /:log-dir "([^"]+)/.exec(process.env.METABASE_CRAC_COPY)[1];
    fs.mkdirSync(logDir, { recursive: true });
    fs.appendFileSync(logDir + "/test.log", "log of the copy\\n");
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

type Env = Record<string, string>;
type Step = { uses?: string; run?: string; if?: string };

describe("the E2E shard's workflow", () => {
  it("deletes the image, also when cancelled, before anything is uploaded", () => {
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
      "e2e/support",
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
    writeFileSync(path("e2e/snapshots/default.sql"), "en");
    writeFileSync(path("e2e/snapshots/blank.sql"), "en");
    writeFileSync(
      path("e2e/support/cypress_sample_instance_data.json"),
      JSON.stringify({ loginCache: { admin: { sessionId: "session" } } }),
    );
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
      CYPRESS_MB_ALL_FEATURES_TOKEN: "token",
      E2E_CRAC_TEST: dir,
    };
  });

  const start = (args: string[], extraEnv: Env = {}) => {
    const child = spawn(SCRIPT, args, {
      cwd: dir,
      env: { ...env, ...extraEnv },
      stdio: ["ignore", "pipe", "pipe"],
    });
    running.push(child);
    let output = "";
    child.stdout.on("data", (data: Buffer) => (output += data));
    child.stderr.on("data", (data: Buffer) => (output += data));
    const done = new Promise<{ code: number | null; output: string }>(
      (resolve) => child.on("close", (code) => resolve({ code, output })),
    );
    return { child, done };
  };

  const run = (args: string[], extraEnv: Env = {}) =>
    start(args, extraEnv).done;

  const expectStarted = async (extraEnv: Env = {}) => {
    const { code, output } = await run(["start"], extraEnv);
    expect({ code, output }).toEqual({ code: 0, output });
  };

  const waitFor = async (isDone: () => boolean) => {
    while (!isDone()) {
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
  };

  const runningWithArgument = (argument: string) =>
    execFileSync("ps", ["-eo", "stat,args"], { encoding: "utf8" })
      .split("\n")
      .filter((line) => !line.startsWith("Z") && line.includes(argument));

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
    expect(read("output")).toBe("incomplete=false\n");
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
    expect(read("logs/test.log")).toBe("log of the copy\nfrom the copy\n");
    expect(read("logs/before-checkpoint.log")).toBe("from the original\n");
  });

  it("fails with the exit code of the specs, and is then not incomplete", async () => {
    await expectStarted();
    expect(await run(["run", "bash", "-c", "exit 7"])).toMatchObject({
      code: 7,
    });
    expect(read("output")).toBe("incomplete=false\n");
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
      await waitFor(() => existsSync(path("specs-run")));
      const hidden = read("hidden").trim();
      await waitFor(() => runningWithArgument(`sleep ${hidden}`).length === 1);
      child.kill(signal);
      expect((await done).code).toBe(signal === "SIGINT" ? 130 : 143);
      expect(runningWithArgument(hidden)).toEqual([]);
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
    await waitFor(() => existsSync(path("specs-run")));
    child.kill("SIGKILL");
    // the specs, which are still running, hold its output open
    expect(existsSync(path("runner-temp/crac-e2e/image"))).toBe(true);
    expect(await run(["clean"])).toMatchObject({ code: 0 });
    await done;
    // so that the workflow fails the job
    expect(read("output")).toBe("");
    expectNothingLeft();
    expect(await run(["clean"])).toMatchObject({ code: 0 });
  });

  it("refuses a JDK with another engine, which may need more privileges", async () => {
    const { code, output } = await run(["start"], { FAKE_ENGINE: "criu" });
    expect(code).toBe(1);
    expect(output).toContain("The JDK does not use the Warp engine");
    expectNothingLeft();
  });

  it("measures both kinds of reset, before and after the specs", async () => {
    await expectStarted();
    const { code, output } = await run(["run", "bash", "-c", "exit 7"], {
      CRAC_RESET_ROUNDS: "2",
    });
    expect({ code, output }).toMatchObject({ code: 7 });
    const [before, after] = read("summary").split("| After the specs |");
    const time = String.raw`\| \d+ \| \d+ \| \d+`;
    [before, after].forEach((table) => {
      expect(table).toMatch(
        new RegExp(
          String.raw`\| Reload the default snapshot in a new copy ${time}, \d+ \|`,
        ),
      );
      expect(table).toMatch(
        new RegExp(String.raw`\| Replace that copy ${time}, \d+ \|`),
      );
    });
    [
      "Reload the default snapshot in the copy that ran the specs",
      "Replace the copy that ran the specs",
      String.raw`Restore with the image read from disk \(.*\)`,
    ].forEach((row) => expect(after).toMatch(new RegExp(`${row} ${time}`)));
    expect(before).toContain("saved in this copy, blank.sql default.sql");
    expect(read("requests")).toContain(
      "copy POST /api/testing/restore/default",
    );
    // which would look like a kill for lack of memory
    expect(output).not.toContain("Killed");
    expect(readdirSync(path("e2e/snapshots"))).toEqual([
      "blank.sql",
      "default.sql",
    ]);
    expectNothingLeft();
  });

  it.each([
    [
      { FAKE_BROKEN_URL: "restore/default" },
      "A reload of the default snapshot failed",
    ],
    [{ FAKE_BROKEN_URL: "api/dataset" }, "A query after a reload failed"],
    [
      { FAKE_USELESS_URL: "restore/blank" },
      "A reload of the snapshot blank left a changed setting",
    ],
  ])(
    "is incomplete if a reset does not work in a copy: %j",
    async (extraEnv, error) => {
      await expectStarted();
      const { code, output } = await run(["run", "true"], {
        CRAC_RESET_ROUNDS: "1",
        ...extraEnv,
      });
      expect(code).toBe(1);
      expect(output).toContain(`::error::CRaC: ${error}`);
      expect(output).toContain("log of the copy");
      expect(read("output")).toBe("incomplete=true\n");
      expectNothingLeft();
    },
  );
});
