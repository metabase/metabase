import { type ChildProcess, execFileSync, spawn } from "child_process";
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from "fs";
import { tmpdir } from "os";
import { join } from "path";

const SCRIPT = join(__dirname, "run-backend-test-copies.sh");

// Stand-ins for the Clojure CLI and for a JDK with CRaC. The tests say what each does with shell code in LOADING and
// COPY_<number>. Each leaves a child process behind, as a JVM can.
const FAKE_CLOJURE = `#!/usr/bin/env bash
printf '%s\\n' "$@" > "$RUNNER_TEMP/clojure-args"
for arg in "$@"; do
  case "$arg" in
    -J-XX:CRaCCheckpointTo=*) image="\${arg#*=}" ;;
    '"'*/loaded'"') loaded="\${arg//'"'/}" ;;
  esac
done
sleep 987 &
loaded() { printf '%s\\n' 0 41 42 > "$loaded"; }
checkpoint() { loaded; mkdir "$image"; echo secret > "$image/core"; kill -KILL $$; }
eval "\${LOADING:-checkpoint}"
`;

const FAKE_JAVA = `#!/usr/bin/env bash
[[ "$*" == *PrintFlagsFinal* ]] && { echo "ccstr CRaCEngine = warp"; exit 0; }
setting() { sed -n "s/.*:$1 \\"\\([^\\"]*\\)\\".*/\\1/p" <<< "$METABASE_CRAC_COPY"; }
number="$(sed -n 's/.*:number \\([0-9]*\\).*/\\1/p' <<< "$METABASE_CRAC_COPY")"
sleep 987 &
args="$*"
[ -e "\${args##*CRaCRestoreFrom=}/core" ] || { echo "no image"; exit 9; }
resume() { mkdir -p "$(setting junit-dir)" "$(setting log-dir)"
  echo "log $number" > "$(setting log-dir)/test-log.json"; : > "$(setting running-file)"; }
tests() { echo "testing"; echo "<x/>" > "$(setting junit-dir)/ns-$number.xml"; }
finish() { echo '{}' > "$(setting junit-dir)/mb_hawk_summary.json"; exit "$1"; }
behavior="COPY_$number"
eval "\${!behavior:-resume; tests; finish 0}"
`;

const describeOnLinux = process.platform === "linux" ? describe : describe.skip;

jest.setTimeout(30_000);

describeOnLinux("run-backend-test-copies.sh", () => {
  let dir: string;
  let temp: string;
  let workspace: string;

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "copies-"));
    temp = join(dir, "temp");
    workspace = join(dir, "workspace");
    const bin = join(dir, "bin");
    [temp, workspace, bin].forEach((path) => mkdirSync(path));
    writeFileSync(join(bin, "clojure"), FAKE_CLOJURE);
    writeFileSync(join(bin, "java"), FAKE_JAVA);
    ["clojure", "java"].forEach((name) => chmodSync(join(bin, name), 0o755));
  });

  afterEach(() => {
    rmSync(dir, { recursive: true, force: true });
  });

  const start = (env: Record<string, string>) => {
    // What the script leaves behind can be found by this variable, since processes inherit it.
    const child = spawn(SCRIPT, [":only", "[a-test]"], {
      cwd: workspace,
      env: {
        PATH: `${join(dir, "bin")}:${process.env.PATH}`,
        NODE_ENV: "test",
        JAVA_HOME: dir,
        RUNNER_TEMP: temp,
        GITHUB_OUTPUT: join(dir, "github-output"),
        GITHUB_STEP_SUMMARY: join(dir, "github-summary"),
        CLOJURE_ALIASES: "dev:test",
        TEST_COPIES: "2",
        ...env,
      },
    });
    let output = "";
    child.stdout.on("data", (data) => (output += data));
    child.stderr.on("data", (data) => (output += data));
    const exited = new Promise<{ code: number | null; output: string }>(
      (resolve) => child.on("close", (code) => resolve({ code, output })),
    );
    return { child, exited };
  };

  const run = (env: Record<string, string> = {}) => start(env).exited;

  it("measures and limits time without the wall clock, which can jump", async () => {
    // A clock that jumps an hour ahead at every reading.
    const date = join(dir, "bin", "date");
    writeFileSync(
      date,
      `#!/usr/bin/env bash\necho $(($(wc -c < "${dir}/hours") * 3600000)); printf x >> "${dir}/hours"\n`,
    );
    chmodSync(date, 0o755);
    writeFileSync(join(dir, "hours"), "");
    const { code, output } = await run();
    expect(output).not.toContain("::error::");
    expect(code).toBe(0);
    expect(read("github-summary")).toMatch(/- Total: \d\.\d s\n/);
  });

  const leftovers = () => {
    const processes = readdirSync("/proc")
      .filter((name) => /^\d+$/.test(name))
      .filter((pid) => {
        try {
          return readFileSync(`/proc/${pid}/environ`, "utf8").includes(
            `RUNNER_TEMP=${temp}\0`,
          );
        } catch {
          return false;
        }
      });
    const files = readdirSync(temp).filter((name) => name !== "clojure-args");
    return { processes, files };
  };

  const read = (path: string) =>
    existsSync(join(dir, path)) ? readFileSync(join(dir, path), "utf8") : "";

  const nothing = { processes: [], files: [] };

  it("passes when every copy passes, and keeps the reports and logs of each", async () => {
    const { code, output } = await run();
    expect(output).not.toContain("::error::");
    expect(code).toBe(0);
    expect(output).toContain("[copy-1] testing");
    expect(output).toContain("[copy-2] testing");
    expect(
      ["copy-1/ns-1.xml", "copy-2/ns-2.xml"].map((file) =>
        existsSync(join(workspace, "target/junit", file)),
      ),
    ).toEqual([true, true]);
    expect(read("workspace/logs/test-log-copy-2.json")).toBe("log 2\n");
    expect(read("github-output")).toBe("");
    expect(read("github-summary")).toMatch(
      /Start of the JVM: .* s\n- Load: .* s\n- Suspend and checkpoint: .* s\n(.*\n)*- Copy 2 ran its tests in .* s\. They took 42 s when recorded\..*\n(.*\n)*- Total: .* s\n/,
    );
    expect(read("temp/clojure-args")).toContain(":only\n[a-test]\n");
    expect(leftovers()).toEqual(nothing);
  });

  it("fails when a test failed in one copy, and calls the run complete", async () => {
    const { code, output } = await run({ COPY_2: "resume; tests; finish 1" });
    expect(code).toBe(1);
    expect(output).toContain("::error::Tests failed in copy 2");
    expect(read("github-output")).toBe("");
    expect(leftovers()).toEqual(nothing);
  });

  it.each([
    [
      "loading fails",
      { LOADING: "exit 1" },
      "Loading the tests failed, with exit code 1",
    ],
    [
      "the loading JVM is killed",
      { LOADING: "kill -KILL $$" },
      "The JVM that loads the tests was lost: exit code 137",
    ],
    [
      "loading hangs",
      { LOADING: "sleep 987", LOAD_LIMIT_SECONDS: "1" },
      "The tests were not loaded within 1 seconds",
    ],
    [
      "the checkpoint is blocked",
      { LOADING: "loaded; exit 1" },
      "The checkpoint failed, with exit code 1",
    ],
    [
      "the checkpoint hangs",
      { LOADING: "loaded; sleep 987", CHECKPOINT_LIMIT_SECONDS: "1" },
      "The checkpoint did not finish within 1 seconds",
    ],
    [
      "a copy is not restored",
      { COPY_2: "exit 1", COPY_1: "resume; sleep 987" },
      "Copy 2 was not restored: exit code 1",
    ],
    [
      "a copy runs out of heap during its restore",
      { COPY_2: "exit 3", COPY_1: "resume; sleep 987" },
      "Copy 2 was not restored: it ran out of its heap of 2560m",
    ],
    [
      "a restore hangs",
      { COPY_2: "sleep 987", RESTORE_LIMIT_SECONDS: "1" },
      "Copy 2 was not restored within 1 seconds",
    ],
    [
      "a copy is killed",
      { COPY_1: "resume; tests; kill -KILL $$" },
      "Copy 1 was lost before its tests finished: exit code 137, so it was killed, most likely because the machine ran out of memory",
    ],
    [
      "a copy runs out of heap",
      { COPY_1: "resume; tests; exit 3" },
      "Copy 1 ran out of its heap of 2560m before its tests finished",
    ],
    [
      "a copy exits with code 0 and no summary",
      { COPY_1: "resume; tests; exit 0" },
      "Copy 1 exited with code 0 before its tests finished",
    ],
    [
      "the tests hang",
      { COPY_1: "resume; tests; sleep 987", TEST_LIMIT_SECONDS: "3" },
      "The tests did not finish within 3 seconds",
    ],
  ])(
    "fails with an error of its own, and asks for a full re-run, when %s",
    async (_, env, error) => {
      const { code, output } = await run(env);
      expect(output).toContain(`::error::${error}`);
      expect(code).not.toBe(0);
      expect(read("github-output")).toBe("incomplete=true\n");
      expect(leftovers()).toEqual(nothing);
    },
  );

  it("asks for a full re-run when the directory of the image cannot be deleted", async () => {
    const stuck = '"$(dirname "$(setting running-file)")/stuck"';
    const { code, output } = await run({
      COPY_1: `resume; tests; mkdir -p ${stuck}/x; chmod 500 ${stuck}; finish 0`,
    });
    execFileSync("chmod", ["-R", "u+w", temp]);
    expect(output).toContain("::error::The image was not deleted");
    expect(code).toBe(1);
    expect(read("github-output")).toBe("incomplete=true\n");
  });

  const until = async (condition: () => boolean) => {
    const end = Date.now() + 10_000;
    while (!condition()) {
      if (Date.now() > end) {
        throw new Error("timed out");
      }
      await new Promise((resolve) => setTimeout(resolve, 50));
    }
  };

  const cancel = async (child: ChildProcess) => {
    // What a runner sends to the first process of a step.
    child.kill("SIGINT");
    await new Promise((resolve) => setTimeout(resolve, 100));
    child.kill("SIGTERM");
  };

  it("leaves no process and no image when cancelled at a checkpoint", async () => {
    const { child, exited } = start({
      LOADING: 'loaded; mkdir "$image"; echo x > "$image/core"; sleep 987',
    });
    const image = () =>
      readdirSync(temp).some((name) => existsSync(join(temp, name, "image")));
    await until(image);
    await cancel(child);
    expect((await exited).code).not.toBe(0);
    expect(leftovers()).toEqual(nothing);
  });

  it("deletes the image once all copies run, and leaves no process when cancelled", async () => {
    const { child, exited } = start({
      COPY_1: "resume; tests; sleep 987",
      COPY_2: "resume; tests; sleep 987",
    });
    let output = "";
    child.stdout?.on("data", (data) => (output += data));
    await until(() => output.includes("the image is deleted"));
    expect(
      execFileSync("find", [temp, "-name", "core"], { encoding: "utf8" }),
    ).toBe("");
    await cancel(child);
    expect((await exited).code).not.toBe(0);
    expect(existsSync(join(workspace, "logs/test-log-copy-1.json"))).toBe(true);
    expect(leftovers()).toEqual(nothing);
  });
});
