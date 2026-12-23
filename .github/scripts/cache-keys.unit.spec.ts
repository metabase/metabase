import { execFileSync } from "child_process";
import { mkdtempSync, rmSync, writeFileSync } from "fs";
import { tmpdir } from "os";
import { delimiter, join } from "path";

const SCRIPT = join(__dirname, "cache-keys.sh");

const CACHES = ["m2", "bun-store", "cypress"];

// stderr is inherited by default, so the deliberate-failure case below would print a literal
// `::error::` line - which GitHub Actions reads as an annotation directive, making a passing run
// annotate itself with an error.
const run = (args: string[] = [], env: NodeJS.ProcessEnv = {}, quiet = false) =>
  execFileSync(SCRIPT, args, {
    encoding: "utf8",
    stdio: quiet ? ["ignore", "pipe", "ignore"] : "pipe",
    env: { ...process.env, RUNNER_OS: "Linux", GITHUB_SHA: "abc123", ...env },
  });

const get = (name: string, env: NodeJS.ProcessEnv = {}) =>
  run([name], env).trimEnd();

describe("cache-keys.sh", () => {
  it("is deterministic for a given tree", () => {
    expect(run()).toEqual(run());
  });

  it("emits every cache's path, key and restore key", () => {
    for (const cache of CACHES) {
      expect(get(`${cache}-path`)).not.toEqual("");
      expect(get(`${cache}-key`)).not.toEqual("");
      expect(get(`${cache}-restore-key`)).not.toEqual("");
    }
  });

  it("emits an exact, runner-scoped cache for generated font subsets only", () => {
    const spec = run(["font-subsets"], { RUNNER_ARCH: "X64" });
    expect(spec).toMatch(
      /^font-subsets-path=node_modules\/\.cache\/font-subsets\nfont-subsets-key=font-subsets-Linux-X64-[a-f0-9]{64}\n$/,
    );
    expect(run(["font-subsets"], { RUNNER_ARCH: "X64" })).toBe(spec);
    expect(run(["font-subsets"], { RUNNER_ARCH: "ARM64" })).not.toBe(spec);
  });

  it("emits a deterministic, exact CLJS cache scoped to the runner and toolchain", () => {
    const bin = mkdtempSync(join(tmpdir(), "cljs-tools-test-"));
    const writeTool = (tool: string, script: string) => {
      writeFileSync(join(bin, tool), `#!/bin/sh\n${script}\n`, { mode: 0o755 });
    };
    try {
      writeTool(
        "java",
        'echo "java 25 ${JAVA_TOOL_OPTIONS-} ${_JAVA_OPTIONS-}" >&2',
      );
      writeTool("clojure", "echo 'clojure 1'");
      const env = {
        PATH: `${bin}${delimiter}${process.env.PATH}`,
        RUNNER_ARCH: "X64",
        JAVA_TOOL_OPTIONS: "",
        _JAVA_OPTIONS: "",
      };
      const spec = run(["cljs-release"], env);
      expect(spec).toMatch(
        /^cljs-release-path<<CACHE_KEYS_EOF\ntarget\/cljs_release\ntarget\/cljs_release\.manifest\.json\nCACHE_KEYS_EOF\ncljs-release-key=cljs-release-Linux-X64-[a-f0-9]{64}\n$/,
      );
      expect(
        run(["cljs-release"], {
          ...env,
          JAVA_TOOL_OPTIONS: "ignored",
          _JAVA_OPTIONS: "ignored",
        }),
      ).toBe(spec);
      expect(run(["cljs-release"], { ...env, RUNNER_ARCH: "ARM64" })).toBe(
        spec.replace("Linux-X64-", "Linux-ARM64-"),
      );
      writeTool("java", 'echo "java 26" >&2');
      const javaChanged = run(["cljs-release"], env);
      expect(javaChanged).not.toBe(spec);
      writeTool("clojure", "echo 'clojure 2'");
      expect(run(["cljs-release"], env)).not.toBe(javaChanged);
      writeTool("clojure", "exit 1");
      expect(() => run(["cljs-release"], env, true)).toThrow();
    } finally {
      rmSync(bin, { recursive: true, force: true });
    }
  });

  // Silently returning "" for a name that does not exist is how a caller ends up building a key with a
  // hole in it.
  it("fails on an unknown output name", () => {
    expect(() => run(["no-such-output"], {}, true)).toThrow();
  });

  // A key equal to its own restore prefix points every dependency set at one entry, and nothing reports
  // it. This is the failure the script exists to prevent.
  it("never emits a key equal to its own restore prefix", () => {
    for (const cache of CACHES) {
      const key = get(`${cache}-key`);
      const prefix = get(`${cache}-restore-key`);
      expect(key.startsWith(prefix)).toBe(true);
      expect(key.length).toBeGreaterThan(prefix.length);
    }
  });

  it("scopes every key to the runner OS", () => {
    for (const cache of CACHES) {
      expect(get(`${cache}-key`, { RUNNER_OS: "Linux" })).not.toEqual(
        get(`${cache}-key`, { RUNNER_OS: "macOS" }),
      );
    }
  });

  // Home paths must be absolute: actions/cache expands a tilde but a shell assigning one to a variable
  // does not, and would create a directory literally named `~`.
  it("emits absolute paths for home directory locations", () => {
    expect(get("bun-store-path").startsWith("/")).toBe(true);
    expect(get("cypress-path").startsWith("/")).toBe(true);
    for (const line of get("m2-path").split("\n")) {
      expect(line.startsWith("~")).toBe(false);
    }
  });

  // The Cypress binary depends on the Cypress version alone, so an unrelated dependency bump must not
  // invalidate a 200MB download.
  it("keys the Cypress binary on the resolved version, not the lockfile", () => {
    expect(get("cypress-key")).toMatch(/^cypress-Linux-\d+\.\d+\.\d+/);
  });
});
