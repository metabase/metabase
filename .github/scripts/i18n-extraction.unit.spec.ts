import { spawnSync } from "node:child_process";
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { devNull, tmpdir } from "node:os";
import path from "node:path";

const catalog = "locales/metabase-frontend.pot";

function extract(cwd: string, secondFile: string) {
  writeFileSync(path.join(cwd, "first.ts"), "t`First message`");
  writeFileSync(path.join(cwd, "second.tsx"), secondFile);
  return spawnSync(
    process.execPath,
    [
      require.resolve("@babel/cli/bin/babel.js"),
      "--config-file",
      path.resolve("babel.config.json"),
      "-o",
      devNull,
      "first.ts",
      "second.tsx",
    ],
    { cwd, env: { ...process.env, BABEL_ENV: "extract" }, encoding: "utf8" },
  );
}

describe("frontend translation extraction", () => {
  let cwd: string;

  beforeEach(() => {
    cwd = mkdtempSync(path.join(tmpdir(), "i18n-extract-"));
  });

  afterEach(() => {
    rmSync(cwd, { recursive: true, force: true });
  });

  it("publishes one catalog containing messages from both files", () => {
    const { status } = extract(cwd, "t`Second message`");

    expect(status).toBe(0);
    const pot = readFileSync(path.join(cwd, catalog), "utf8");
    expect(pot).toContain('#: first.ts:1\nmsgid "First message"');
    expect(pot).toContain('#: second.tsx:1\nmsgid "Second message"');
  });

  it("rejects an invalid tag without publishing a partial catalog", () => {
    const { status, stderr } = extract(cwd, "t`...`");

    expect(status).toBe(1);
    expect(stderr).toContain("Can not translate");
    expect(existsSync(path.join(cwd, catalog))).toBe(false);
  });
});
