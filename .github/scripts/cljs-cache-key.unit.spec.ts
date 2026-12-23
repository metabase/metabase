import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";

import {
  computeCljsCacheSpec,
  extractDepsFromSource,
  verifyAnaCoverage,
  walkCljsReleaseFiles,
} from "./cljs-cache-key.mjs";

const REPO_ROOT = resolve(__dirname, "../..");
const SCRIPT = resolve(__dirname, "cljs-cache-key.mjs");

function writeFixture(root: string, relPath: string, content: string) {
  const abs = join(root, relPath);
  mkdirSync(join(abs, ".."), { recursive: true });
  writeFileSync(abs, content, "utf8");
}

function makeMinimalRepo() {
  const dir = mkdtempSync(join(tmpdir(), "cljs-cache-key-test-"));
  writeFixture(
    dir,
    "shadow-cljs.edn",
    `{:builds {:app {:entries [metabase.entry]
                    :build-hooks [(metabase.shadow.hooks/my-hook)]}}}`,
  );
  writeFixture(dir, "deps.edn", `{:deps {}}`);
  writeFixture(dir, "bun.lock", `"shadow-cljs": ["shadow-cljs@3.3.6", ""]`);
  writeFixture(
    dir,
    ".github/scripts/cache-keys.sh",
    `CLOJURE_VERSION="1.12.0.1488"\n`,
  );
  writeFixture(
    dir,
    "resources/data_readers.clj",
    `{t metabase.reader/parse}\n`,
  );
  writeFixture(
    dir,
    "dev/shadow/metabase/shadow/hooks.clj",
    `(ns metabase.shadow.hooks (:require [metabase.hook-helper]))\n`,
  );
  writeFixture(
    dir,
    "src/metabase/hook_helper.clj",
    `(ns metabase.hook-helper)\n`,
  );
  writeFixture(dir, "src/metabase/reader.clj", `(ns metabase.reader)\n`);
  writeFixture(
    dir,
    "src/metabase/entry.cljs",
    `(ns metabase.entry
       (:require
        [metabase.shared :as shared]
        [metabase.with-companion :as wc]
        [metabase.inline-macro :include-macros true])
       (:require-macros [metabase.explicit-macro]))`,
  );
  writeFixture(
    dir,
    "src/metabase/shared.cljc",
    `(ns metabase.shared
       (:require
        #?(:clj [metabase.clj-only-backend]
           :cljs [metabase.cljs-only-dep])
        [metabase.prefix [a :as a] [b :as b]]))`,
  );
  writeFixture(
    dir,
    "src/metabase/clj_only_backend.clj",
    `(ns metabase.clj-only-backend)\n`,
  );
  writeFixture(
    dir,
    "src/metabase/cljs_only_dep.cljs",
    `(ns metabase.cljs-only-dep)\n`,
  );
  writeFixture(dir, "src/metabase/prefix/a.cljc", `(ns metabase.prefix.a)\n`);
  writeFixture(dir, "src/metabase/prefix/b.cljc", `(ns metabase.prefix.b)\n`);
  writeFixture(
    dir,
    "src/metabase/with_companion.cljs",
    `(ns metabase.with-companion)\n`,
  );
  writeFixture(
    dir,
    "src/metabase/with_companion.clj",
    `(ns metabase.with-companion (:require [metabase.macro-dep]))\n`,
  );
  writeFixture(dir, "src/metabase/macro_dep.clj", `(ns metabase.macro-dep)\n`);
  writeFixture(
    dir,
    "src/metabase/inline_macro.cljc",
    `(ns metabase.inline-macro
       #?(:clj (:require [metabase.inline-macro-clj])))
     #?(:clj (defmacro m [] nil))`,
  );
  writeFixture(
    dir,
    "src/metabase/inline_macro_clj.clj",
    `(ns metabase.inline-macro-clj)\n`,
  );
  writeFixture(
    dir,
    "src/metabase/explicit_macro.clj",
    `(ns metabase.explicit-macro)\n`,
  );
  writeFixture(
    dir,
    "src/metabase/unrelated_backend.clj",
    `(ns metabase.unrelated-backend)\n`,
  );
  return dir;
}

describe("cljs-cache-key.mjs", () => {
  it("extracts CLJS and macro dependencies respecting reader conditionals and prefix lists", () => {
    const src = `(ns metabase.sample
      (:require
       #?(:clj [metabase.backend-only]
          :cljs-release [metabase.release-only]
          :cljs-dev [metabase.dev-only])
       [metabase.pkg [one :as o] [two :refer-macros [m]]]
       [metabase.inc :include-macros true])
      (:require-macros [metabase.mac]))`;

    const cljsDeps = extractDepsFromSource(src, "cljs");
    expect([...cljsDeps.runtime].sort()).toEqual([
      "metabase.inc",
      "metabase.pkg.one",
      "metabase.pkg.two",
      "metabase.release-only",
    ]);
    expect([...cljsDeps.macros].sort()).toEqual([
      "metabase.inc",
      "metabase.mac",
      "metabase.pkg.two",
    ]);

    const cljDeps = extractDepsFromSource(src, "clj");
    expect([...cljDeps.runtime]).toContain("metabase.backend-only");
    expect([...cljDeps.runtime]).not.toContain("metabase.release-only");
  });

  it("walks CLJS entries, hooks, data readers, and macro deps without pulling unrelated backend .clj files", () => {
    const dir = makeMinimalRepo();
    try {
      const files = walkCljsReleaseFiles(dir);
      expect(files).toEqual([
        "deps.edn",
        "dev/shadow/metabase/shadow/hooks.clj",
        "resources/data_readers.clj",
        "shadow-cljs.edn",
        "src/metabase/cljs_only_dep.cljs",
        "src/metabase/entry.cljs",
        "src/metabase/explicit_macro.clj",
        "src/metabase/hook_helper.clj",
        "src/metabase/inline_macro.cljc",
        "src/metabase/inline_macro_clj.clj",
        "src/metabase/macro_dep.clj",
        "src/metabase/prefix/a.cljc",
        "src/metabase/prefix/b.cljc",
        "src/metabase/reader.clj",
        "src/metabase/shared.cljc",
        "src/metabase/with_companion.clj",
        "src/metabase/with_companion.cljs",
      ]);
      expect(files).not.toContain("src/metabase/clj_only_backend.clj");
      expect(files).not.toContain("src/metabase/unrelated_backend.clj");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("invalidates the key when a walked macro dependency changes and ignores unrelated backend files", () => {
    const dir = makeMinimalRepo();
    try {
      const before = computeCljsCacheSpec(dir, { RUNNER_OS: "Linux" }).key;

      writeFixture(
        dir,
        "src/metabase/unrelated_backend.clj",
        `(ns metabase.unrelated-backend) (def x 2)\n`,
      );
      expect(computeCljsCacheSpec(dir, { RUNNER_OS: "Linux" }).key).toBe(
        before,
      );

      writeFixture(
        dir,
        "src/metabase/macro_dep.clj",
        `(ns metabase.macro-dep) (def changed true)\n`,
      );
      expect(computeCljsCacheSpec(dir, { RUNNER_OS: "Linux" }).key).not.toBe(
        before,
      );
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("detects unwalked files in --verify-ana", () => {
    const dir = makeMinimalRepo();
    try {
      const hiddenPath = join(dir, "src/metabase/unrelated_backend.clj");
      writeFixture(
        dir,
        ".shadow-cljs/builds/app/release/ana/metabase/entry.cljs.cache.transit.json",
        JSON.stringify([
          "^ ",
          "~:clj-info",
          ["^ ", `file:${hiddenPath}`, 12345],
        ]),
      );

      const res = verifyAnaCoverage(dir, ".shadow-cljs/builds/app/release/ana");
      expect(res.missing).toEqual(["src/metabase/unrelated_backend.clj"]);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("emits deterministic OS-scoped output for the real repository", () => {
    const run = (args: string[], env: NodeJS.ProcessEnv = {}) =>
      execFileSync("node", [SCRIPT, ...args], {
        cwd: REPO_ROOT,
        encoding: "utf8",
        env: { ...process.env, RUNNER_OS: "Linux", ...env },
      }).trim();

    const k1 = run(["cljs-release-key"]);
    const k2 = run(["cljs-release-key"]);
    expect(k1).toBe(k2);
    expect(k1).toMatch(/^cljs-release-Linux-v1-[0-9a-f]{64}$/);
    expect(run(["cljs-release-path"])).toBe("target/cljs_release");
    expect(run(["cljs-release-key"], { RUNNER_OS: "macOS" })).not.toBe(k1);
  });
});
