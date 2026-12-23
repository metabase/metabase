import { execFileSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";

import {
  isStaticVizInputFile,
  parseStaticVizManifest,
  verifyStaticVizManifest,
} from "./static-viz-cache-key.mjs";

const REPO_ROOT = resolve(__dirname, "../..");
const SCRIPT = resolve(__dirname, "static-viz-cache-key.mjs");

describe("static-viz-cache-key.mjs", () => {
  it("includes production frontend sources and excludes specs and stories", () => {
    expect(
      isStaticVizInputFile("frontend/src/metabase/app-static-viz.ts"),
    ).toBe(true);
    expect(
      isStaticVizInputFile(
        "enterprise/frontend/src/metabase-enterprise/static-viz-overrides.ts",
      ),
    ).toBe(true);
    expect(isStaticVizInputFile("rspack.static-viz.config.js")).toBe(true);
    expect(isStaticVizInputFile("patches/echarts+6.1.0.patch")).toBe(true);
    expect(isStaticVizInputFile("frontend/build/shared/constants.js")).toBe(
      true,
    );
    expect(
      isStaticVizInputFile(
        "frontend/src/metabase/static-viz/index.unit.spec.ts",
      ),
    ).toBe(false);
    expect(
      isStaticVizInputFile("frontend/src/metabase/ui/Button.stories.tsx"),
    ).toBe(false);
    expect(
      isStaticVizInputFile("frontend/src/metabase/foo/__mocks__/bar.ts"),
    ).toBe(false);
  });

  it("parses folded scalar entries from js-yaml manifests", () => {
    const sample = `static_viz:
  - frontend/src/metabase/app-static-viz.ts
  - >-
    frontend/src/metabase/very/long/path/that/js-yaml/wrapped/file.ts
  - target/cljs_release/metabase.types.core.js
`;
    expect(parseStaticVizManifest(sample)).toEqual([
      "frontend/src/metabase/app-static-viz.ts",
      "frontend/src/metabase/very/long/path/that/js-yaml/wrapped/file.ts",
      "target/cljs_release/metabase.types.core.js",
    ]);
  });

  it("reports missing entries when a manifest references an uncovered file", () => {
    const dir = mkdtempSync(join(tmpdir(), "sv-manifest-test-"));
    try {
      const manifest = join(dir, "static-viz-sources.yaml");
      writeFileSync(
        manifest,
        `static_viz:
  - frontend/src/metabase/app-static-viz.ts
  - target/cljs_release/cljs.core.js
  - some-uncovered-dir/extra.ts
`,
        "utf8",
      );
      const res = verifyStaticVizManifest(REPO_ROOT, manifest);
      expect(res.checked).toBe(2);
      expect(res.missing).toEqual(["some-uncovered-dir/extra.ts"]);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("emits distinct deterministic keys for ee and oss editions", () => {
    const run = (args: string[], env: NodeJS.ProcessEnv = {}) =>
      execFileSync("node", [SCRIPT, ...args], {
        cwd: REPO_ROOT,
        encoding: "utf8",
        env: { ...process.env, RUNNER_OS: "Linux", ...env },
      }).trim();

    const ee = run(["static-viz-ee-key"]);
    const oss = run(["static-viz-oss-key"]);
    expect(ee).toMatch(/^static-viz-ee-Linux-v1-[0-9a-f]{64}$/);
    expect(oss).toMatch(/^static-viz-oss-Linux-v1-[0-9a-f]{64}$/);
    expect(ee).not.toBe(oss);
    expect(run(["--edition", "ee", "static-viz-key"])).toBe(ee);
    expect(run(["static-viz-path"])).toBe(
      "resources/frontend_client/app/dist\n.github/static-viz-sources.yaml",
    );
  });
});
