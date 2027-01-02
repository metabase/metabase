import { execFileSync } from "child_process";
import path from "path";

import { CLJS_OUTPUT_PATHS } from "./resolve-aliases";

const ROOT_PATH = path.resolve(__dirname, "../../../..");

const RSPACK_CONFIG_FILES = [
  "rspack.main.config.js",
  "rspack.static-viz.config.js",
  "rspack.embedding-sdk-bundle.config.js",
  "rspack.embedding-sdk-package.config.js",
];

type InspectedConfig = {
  stringExcludes: string[] | null;
  regexMatchesCljsWorktree: boolean | null;
  envKeys: string[] | null;
};

// @rspack/core v2 ships ESM that Node 22+ loads via native require(esm), which
// Jest's sandboxed CJS module loader does not support. Inspect the real configs
// in a Node child process so the test exercises the exact runtime Rspack uses.
function inspectRspackConfigs(): Record<string, InspectedConfig> {
  const script = `
const path = require("path");
const root = process.cwd();
const files = ${JSON.stringify(RSPACK_CONFIG_FILES)};
const results = {};
for (const filename of files) {
  const mod = require(path.join(root, filename));
  const cfg = typeof mod === "function" ? mod() : Array.isArray(mod) ? mod[0] : mod;
  const tsRule = cfg.module.rules.find(
    (r) => r && r.exclude && r.test && String(r.test).includes("tsx"),
  );
  const excludes = Array.isArray(tsRule?.exclude) ? tsRule.exclude : null;
  const regexMatchesCljsWorktree = excludes
    ? excludes.some((entry) => entry instanceof RegExp && entry.test("/cljs-ts-mage/src/a.ts"))
    : null;
  const envPlugin = cfg.plugins?.find(
    (plugin) => plugin && Array.isArray(plugin.keys) && plugin.keys.includes("WEBPACK_BUNDLE"),
  );
  results[filename] = {
    stringExcludes: excludes ? excludes.filter((entry) => typeof entry === "string") : null,
    regexMatchesCljsWorktree,
    envKeys: envPlugin ? envPlugin.keys : null,
  };
}
process.stdout.write(JSON.stringify(results));
`;
  const stdout = execFileSync(process.execPath, ["-e", script], {
    cwd: ROOT_PATH,
    encoding: "utf8",
  });
  // JSON.parse returns `any`; the child script above constructs this exact shape.
  return JSON.parse(stdout) as Record<string, InspectedConfig>;
}

describe("Rspack CLJS output excludes", () => {
  const inspected = inspectRspackConfigs();

  it("exports both release and dev CLJS output paths", () => {
    expect(CLJS_OUTPUT_PATHS).toHaveLength(2);
    expect(CLJS_OUTPUT_PATHS).toContain(
      path.join(ROOT_PATH, "target", "cljs_release"),
    );
    expect(CLJS_OUTPUT_PATHS).toContain(
      path.join(ROOT_PATH, "target", "cljs_dev"),
    );
  });

  it.each(RSPACK_CONFIG_FILES)(
    "%s excludes CLJS_OUTPUT_PATHS without matching repo paths containing 'cljs'",
    (filename) => {
      const info = inspected[filename];
      expect(info.stringExcludes).not.toBeNull();
      for (const cljsPath of CLJS_OUTPUT_PATHS) {
        expect(info.stringExcludes).toContain(cljsPath);
      }
      expect(info.regexMatchesCljsWorktree).toBe(false);
    },
  );

  it("rspack.main.config.js forwards ENABLE_CLJS_HOT_RELOAD and ENABLE_CLJS_DEV_TOOLS", () => {
    const info = inspected["rspack.main.config.js"];
    expect(info.envKeys).not.toBeNull();
    expect(info.envKeys).toContain("ENABLE_CLJS_HOT_RELOAD");
    expect(info.envKeys).toContain("ENABLE_CLJS_DEV_TOOLS");
  });
});
