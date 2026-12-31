import { execFileSync } from "child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "fs";
import { tmpdir } from "os";
import { dirname, join } from "path";

const SCRIPT = join(__dirname, "uberjar-content-key.sh");

const runKey = (cwd: string, args: string[], quiet = false) =>
  execFileSync(SCRIPT, args, {
    cwd,
    encoding: "utf8",
    stdio: quiet ? ["ignore", "pipe", "ignore"] : "pipe",
  }).trimEnd();

const git = (cwd: string, args: string[]) =>
  execFileSync("git", args, { cwd, encoding: "utf8", stdio: "pipe" });

const writeTracked = (repo: string, relPath: string, content: string) => {
  const abs = join(repo, relPath);
  mkdirSync(dirname(abs), { recursive: true });
  writeFileSync(abs, content);
  git(repo, ["add", relPath]);
};

const createFixtureRepo = () => {
  const repo = mkdtempSync(join(tmpdir(), "uberjar-content-key-"));
  git(repo, ["init", "--quiet"]);
  const baseFiles: Record<string, string> = {
    "README.md": "# Metabase\n",
    "src/metabase/core.clj": "(ns metabase.core)\n",
    "modules/drivers/postgres/src/metabase/driver/postgres.clj":
      "(ns metabase.driver.postgres)\n",
    "modules/drivers/postgres/test/metabase/driver/postgres_test.clj":
      "(ns metabase.driver.postgres-test)\n",
    "frontend/src/app.ts": "export const x = 1;\n",
    "frontend/src/app.unit.spec.ts": "test('x', () => {});\n",
    "frontend/src/app.stories.tsx": "export default {};\n",
    "resources/commands/header.md": "# Header\n",
    ".clj-kondo/config/modules/config.edn": "{:modules {}}\n",
    ".clj-kondo/ratchets.edn": "{}\n",
    "dev/shadow/metabase/shadow/hooks.clj": "(ns metabase.shadow.hooks)\n",
    "dev/src/dev.clj": "(ns dev)\n",
    "test/metabase/core_test.clj": "(ns metabase.core-test)\n",
    "e2e/test/scenarios/foo.cy.spec.ts": "it('runs', () => {});\n",
    "docs/index.md": "# Docs\n",
    "docs/sub/page.md": "# Sub\n",
    "docs/sub/image.png": "png-bytes",
    "docs/embedding/sdk/snippets/authentication/express.ts":
      "export const auth = 1;\n",
    "docs/embedding/node_modules/pkg/README.md": "# Pkg\n",
    ".github/workflows/uberjar.yml": "name: Build Uberjar\n",
    ".github/workflows/lint.yml": "name: Lint\n",
    ".github/actions/prepare-frontend/action.yml": "name: fe\n",
    ".github/actions/prepare-backend/action.yml": "name: be\n",
    ".github/actions/prepare-node-bun/action.yml": "name: node\n",
    ".github/scripts/cache-keys.sh": "#!/usr/bin/env bash\n",
    ".github/scripts/uberjar-content-key.sh": "#!/usr/bin/env bash\n",
  };
  for (const [path, content] of Object.entries(baseFiles)) {
    writeTracked(repo, path, content);
  }
  return repo;
};

describe("uberjar-content-key.sh", () => {
  it("fails when edition is missing or invalid", () => {
    const repo = createFixtureRepo();
    try {
      expect(() => runKey(repo, [], true)).toThrow();
      expect(() => runKey(repo, ["pro"], true)).toThrow();
    } finally {
      rmSync(repo, { recursive: true, force: true });
    }
  });

  it("produces deterministic, distinct SHA-256 keys for ee and oss", () => {
    const repo = createFixtureRepo();
    try {
      const ee1 = runKey(repo, ["ee"]);
      const ee2 = runKey(repo, ["ee"]);
      const oss = runKey(repo, ["oss"]);
      expect(ee1).toMatch(/^[0-9a-f]{64}$/);
      expect(oss).toMatch(/^[0-9a-f]{64}$/);
      expect(ee1).toEqual(ee2);
      expect(ee1).not.toEqual(oss);
    } finally {
      rmSync(repo, { recursive: true, force: true });
    }
  });

  it("ignores test, driver test, e2e, storybook, unrelated workflow, and root markdown changes", () => {
    const repo = createFixtureRepo();
    try {
      const eeBefore = runKey(repo, ["ee"]);
      const ossBefore = runKey(repo, ["oss"]);

      writeTracked(repo, "README.md", "# Changed\n");
      writeTracked(
        repo,
        "test/metabase/core_test.clj",
        "(ns metabase.core-test) ;; edit\n",
      );
      writeTracked(
        repo,
        "modules/drivers/postgres/test/metabase/driver/postgres_test.clj",
        "(ns metabase.driver.postgres-test) ;; edit\n",
      );
      writeTracked(
        repo,
        "e2e/test/scenarios/foo.cy.spec.ts",
        "it('edited', () => {});\n",
      );
      writeTracked(
        repo,
        "frontend/src/app.unit.spec.ts",
        "test('y', () => {});\n",
      );
      writeTracked(
        repo,
        "frontend/src/app.stories.tsx",
        "export default { title: 'a' };\n",
      );
      writeTracked(repo, "dev/src/dev.clj", "(ns dev) ;; edit\n");
      writeTracked(repo, ".clj-kondo/ratchets.edn", "{:a 1}\n");
      writeTracked(repo, ".github/workflows/lint.yml", "name: Lint v2\n");
      writeTracked(repo, "docs/sub/image.png", "png-bytes-v2");
      writeTracked(
        repo,
        "docs/embedding/node_modules/pkg/README.md",
        "# Pkg v2\n",
      );

      expect(runKey(repo, ["ee"])).toEqual(eeBefore);
      expect(runKey(repo, ["oss"])).toEqual(ossBefore);
    } finally {
      rmSync(repo, { recursive: true, force: true });
    }
  });

  it.each([
    ["src/metabase/core.clj", "(ns metabase.core) ;; edit\n"],
    [
      "modules/drivers/postgres/src/metabase/driver/postgres.clj",
      "(ns metabase.driver.postgres) ;; edit\n",
    ],
    ["frontend/src/app.ts", "export const x = 2;\n"],
    ["resources/commands/header.md", "# Updated Header\n"],
    [".clj-kondo/config/modules/config.edn", "{:modules {:a {}}}\n"],
    [
      "dev/shadow/metabase/shadow/hooks.clj",
      "(ns metabase.shadow.hooks) ;; edit\n",
    ],
    [
      "docs/embedding/sdk/snippets/authentication/express.ts",
      "export const auth = 2;\n",
    ],
    [".github/workflows/uberjar.yml", "name: Build Uberjar v2\n"],
    [".github/actions/prepare-frontend/action.yml", "name: fe v2\n"],
    [".github/actions/prepare-backend/action.yml", "name: be v2\n"],
    [".github/actions/prepare-node-bun/action.yml", "name: node v2\n"],
    [".github/scripts/cache-keys.sh", "#!/usr/bin/env bash\n# v2\n"],
    [".github/scripts/uberjar-content-key.sh", "#!/usr/bin/env bash\n# v2\n"],
  ])("changes both ee and oss keys when %s changes", (relPath, content) => {
    const repo = createFixtureRepo();
    try {
      const eeBefore = runKey(repo, ["ee"]);
      const ossBefore = runKey(repo, ["oss"]);

      writeTracked(repo, relPath, content);

      expect(runKey(repo, ["ee"])).not.toEqual(eeBefore);
      expect(runKey(repo, ["oss"])).not.toEqual(ossBefore);
    } finally {
      rmSync(repo, { recursive: true, force: true });
    }
  });

  it.each([
    ["docs/index.md", "# Docs v2\n"],
    ["docs/sub/page.md", "# Sub v2\n"],
  ])(
    "changes only the ee key when bundled doc %s changes",
    (relPath, content) => {
      const repo = createFixtureRepo();
      try {
        const eeBefore = runKey(repo, ["ee"]);
        const ossBefore = runKey(repo, ["oss"]);

        writeTracked(repo, relPath, content);

        expect(runKey(repo, ["ee"])).not.toEqual(eeBefore);
        expect(runKey(repo, ["oss"])).toEqual(ossBefore);
      } finally {
        rmSync(repo, { recursive: true, force: true });
      }
    },
  );
});
