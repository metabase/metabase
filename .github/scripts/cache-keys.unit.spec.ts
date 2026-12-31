import { execFileSync } from "child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "fs";
import { tmpdir } from "os";
import { join, resolve } from "path";

const SCRIPT = join(__dirname, "cache-keys.sh");
const REPO_ROOT = resolve(__dirname, "../..");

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

  it("emits deterministic OS- and Java-scoped CLJS release keys", () => {
    const linuxKey = run(["--cljs", "cljs-release-key"]).trimEnd();
    const macKey = run(["--cljs", "cljs-release-key"], {
      RUNNER_OS: "macOS",
    }).trimEnd();
    const java21Key = run(["--cljs", "cljs-release-key"], {
      JAVA_VERSION: "21",
    }).trimEnd();

    expect(linuxKey).toMatch(/^cljs-release-Linux-v1-[0-9a-f]{64}$/);
    expect(linuxKey).not.toBe(macKey);
    expect(linuxKey).not.toBe(java21Key);
    expect(run(["--cljs", "cljs-release-path"]).trimEnd()).toBe(
      "target/cljs_release",
    );
  });

  it("emits distinct deterministic static-viz keys for ee and oss editions", () => {
    const ee = run(["--static-viz", "static-viz-ee-key"]).trimEnd();
    const oss = run(["--static-viz", "static-viz-oss-key"]).trimEnd();

    expect(ee).toMatch(/^static-viz-ee-Linux-v1-[0-9a-f]{64}$/);
    expect(oss).toMatch(/^static-viz-oss-Linux-v1-[0-9a-f]{64}$/);
    expect(ee).not.toBe(oss);
    expect(
      run(["--static-viz", "--edition", "ee", "static-viz-key"]).trimEnd(),
    ).toBe(ee);
    expect(run(["--static-viz", "static-viz-path"]).trimEnd()).toBe(
      "resources/frontend_client/app/dist\n.github/static-viz-sources.yaml",
    );
  });

  it("fails --verify-cljs-ana when analyzer transit references an uncovered repo file", () => {
    const dir = mkdtempSync(join(tmpdir(), "cljs-ana-check-"));
    try {
      mkdirSync(join(dir, "metabase"), { recursive: true });
      const uncovered = join(REPO_ROOT, "src/metabase/core/core.clj");
      const covered = join(REPO_ROOT, "src/metabase/util/i18n.clj");
      writeFileSync(
        join(dir, "metabase/sample.cljs.cache.transit.json"),
        JSON.stringify([
          "^ ",
          "~:clj-info",
          ["^ ", `file:${covered}`, 1, `file:${uncovered}`, 2],
        ]),
        "utf8",
      );
      expect(() => run(["--verify-cljs-ana", dir], {}, true)).toThrow();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("verifies static-viz manifests including folded scalar lines and fails on uncovered files", () => {
    const dir = mkdtempSync(join(tmpdir(), "sv-manifest-check-"));
    try {
      const okManifest = join(dir, "ok.yaml");
      writeFileSync(
        okManifest,
        `static_viz:
  - frontend/src/metabase/app-static-viz.ts
  - >-
    frontend/src/metabase/static-viz/index.tsx
  - target/cljs_release/cljs.core.js
`,
        "utf8",
      );
      expect(run(["--verify-static-viz-manifest", okManifest])).toContain(
        "Verified static-viz cache key covers all 2 manifest repo files.",
      );

      const badManifest = join(dir, "bad.yaml");
      writeFileSync(
        badManifest,
        `static_viz:
  - frontend/src/metabase/app-static-viz.ts
  - some-uncovered-dir/extra.ts
`,
        "utf8",
      );
      expect(() =>
        run(["--verify-static-viz-manifest", badManifest], {}, true),
      ).toThrow();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
