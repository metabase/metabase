import { execFileSync } from "child_process";
import { join } from "path";

const SCRIPT = join(__dirname, "uberjar-cache-keys.sh");
const REPO_ROOT = join(__dirname, "../..");

const CACHES = ["translations", "cljs-release", "frontend", "classes"];

const run = (args: string[] = [], env: NodeJS.ProcessEnv = {}, quiet = false) =>
  execFileSync(SCRIPT, args, {
    encoding: "utf8",
    stdio: quiet ? ["ignore", "pipe", "ignore"] : "pipe",
    env: {
      ...process.env,
      RUNNER_OS: "Linux",
      MB_EDITION: "ee",
      JAVA_VERSION: "25",
      NODE_VERSION: "22",
      EMIT_BUNDLE_STATS: "true",
      INSTRUMENT_COVERAGE: "false",
      ...env,
    },
  });

const get = (name: string, env: NodeJS.ProcessEnv = {}) =>
  run([name], env).trimEnd();

describe("uberjar-cache-keys.sh", () => {
  it("is deterministic for a given tree", () => {
    expect(run()).toEqual(run());
  });

  it("emits path, key, and prune prefix for every build cache", () => {
    for (const cache of CACHES) {
      const path = get(`${cache}-path`);
      const key = get(`${cache}-key`);
      const prefix = get(`${cache}-prune-prefix`);
      expect(path).not.toEqual("");
      expect(key.startsWith(prefix)).toBe(true);
      expect(key.slice(prefix.length)).toMatch(/^[0-9a-f]{64}$/);
    }
  });

  it("rejects missing or invalid MB_EDITION and unknown outputs", () => {
    expect(() => run([], { MB_EDITION: "" }, true)).toThrow();
    expect(() => run([], { MB_EDITION: "invalid" }, true)).toThrow();
    expect(() => run(["no-such-output"], {}, true)).toThrow();
  });

  it("shares translations and cljs-release across editions, while separating frontend and classes", () => {
    expect(get("translations-key", { MB_EDITION: "ee" })).toEqual(
      get("translations-key", { MB_EDITION: "oss" }),
    );
    expect(get("cljs-release-key", { MB_EDITION: "ee" })).toEqual(
      get("cljs-release-key", { MB_EDITION: "oss" }),
    );
    expect(get("frontend-key", { MB_EDITION: "ee" })).not.toEqual(
      get("frontend-key", { MB_EDITION: "oss" }),
    );
    expect(get("classes-key", { MB_EDITION: "ee" })).not.toEqual(
      get("classes-key", { MB_EDITION: "oss" }),
    );
  });

  it("scopes keys to OS, toolchain versions, and build flags", () => {
    for (const cache of CACHES) {
      expect(get(`${cache}-key`, { RUNNER_OS: "Linux" })).not.toEqual(
        get(`${cache}-key`, { RUNNER_OS: "macOS" }),
      );
    }
    expect(get("classes-key", { JAVA_VERSION: "21" })).not.toEqual(
      get("classes-key", { JAVA_VERSION: "25" }),
    );
    expect(get("cljs-release-key", { JAVA_VERSION: "21" })).not.toEqual(
      get("cljs-release-key", { JAVA_VERSION: "25" }),
    );
    expect(get("frontend-key", { NODE_VERSION: "20" })).not.toEqual(
      get("frontend-key", { NODE_VERSION: "22" }),
    );
    expect(get("frontend-key", { EMIT_BUNDLE_STATS: "false" })).not.toEqual(
      get("frontend-key", { EMIT_BUNDLE_STATS: "true" }),
    );
    expect(get("frontend-key", { INSTRUMENT_COVERAGE: "true" })).not.toEqual(
      get("frontend-key", { INSTRUMENT_COVERAGE: "false" }),
    );
  });

  it("emits edition-specific frontend paths without tracked asset directories", () => {
    const eePaths = get("frontend-path", {
      MB_EDITION: "ee",
      EMIT_BUNDLE_STATS: "true",
    }).split("\n");
    const ossPaths = get("frontend-path", {
      MB_EDITION: "oss",
      EMIT_BUNDLE_STATS: "false",
    }).split("\n");

    expect(eePaths).toContain("resources/frontend_client/app/embedding-sdk");
    expect(eePaths).toContain("resources/frontend_client/data-app.html");
    expect(eePaths).toContain("target/bundle-stats");
    expect(ossPaths).not.toContain(
      "resources/frontend_client/app/embedding-sdk",
    );
    expect(ossPaths).not.toContain("resources/frontend_client/data-app.html");
    expect(ossPaths).not.toContain("target/bundle-stats");

    for (const p of [...eePaths, ...ossPaths]) {
      expect(p).not.toMatch(/^resources\/frontend_client\/app\/assets/);
      expect(p).not.toMatch(/^resources\/frontend_client\/app\/locales/);
    }
  });

  it("covers every metabase :require-macros target in cljs-release inputs", () => {
    const coveredPrefixes = [
      "src/metabase/classloader/",
      "src/metabase/config/",
      "src/metabase/legacy_mbql/schema/",
      "src/metabase/lib/",
      "src/metabase/util/",
    ];
    const grepOutput = execFileSync(
      "git",
      [
        "grep",
        "-h",
        "-A",
        "4",
        "-E",
        ":require-macros|:include-macros",
        "--",
        "src/**/*.cljs",
        "src/**/*.cljc",
      ],
      { cwd: REPO_ROOT, encoding: "utf8" },
    );
    const macroNamespaces = new Set(
      [...grepOutput.matchAll(/\[(metabase\.[a-z0-9._-]+)/g)].map((m) => m[1]),
    );
    expect(macroNamespaces.size).toBeGreaterThan(0);

    for (const ns of macroNamespaces) {
      const basePath = `src/${ns.replace(/\./g, "/").replace(/-/g, "_")}`;
      const tracked = execFileSync(
        "git",
        ["ls-files", "--", `${basePath}.clj`, `${basePath}.cljc`],
        { cwd: REPO_ROOT, encoding: "utf8" },
      )
        .trim()
        .split("\n")
        .filter(Boolean);
      expect(tracked.length).toBeGreaterThan(0);
      const cljFiles = tracked.filter((file) => file.endsWith(".clj"));
      for (const file of cljFiles) {
        expect(coveredPrefixes.some((prefix) => file.startsWith(prefix))).toBe(
          true,
        );
      }
    }
  });
});
