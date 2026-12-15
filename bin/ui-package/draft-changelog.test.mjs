import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import process from "node:process";
import { test } from "node:test";

const manifest = "frontend/ui-package/package.json";
const changelog = "frontend/ui-package/CHANGELOG.md";
const original = '{"name": "@metabase/ui", "version": "0.1.1"}\n';
const history = "# Changelog\n\n## 0.1.1 (2026-11-01)\n\n- Earlier notes.\n";

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), "ui-changelog-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const git = (...args) =>
    execFileSync("git", args, {
      cwd: root,
      encoding: "utf8",
      stdio: "pipe",
    }).trim();
  const write = (path, content) => {
    const full = join(root, path);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, content);
  };
  const commit = (path, content, subject) => {
    write(path, content);
    git("add", path);
    git("commit", "-qm", subject);
    return git("rev-parse", "HEAD");
  };
  git("init", "-q");
  git("config", "user.name", "Test");
  git("config", "user.email", "test@example.com");
  write(changelog, history);
  git("add", changelog);
  const baseline = commit(manifest, original, "Release UI");
  const run = (script, ...args) =>
    spawnSync(
      process.execPath,
      [
        "--experimental-strip-types",
        join(import.meta.dirname, script + ".mjs"),
        ...args,
      ],
      { cwd: root, encoding: "utf8" },
    );
  const apply = (source, bump, draft, mode = "apply") => {
    const input = join(root, ".git", "draft.json");
    writeFileSync(input, draft);
    return run("bump-version", mode, source, bump, input, "metabase/metabase");
  };
  const contents = (path) => readFileSync(join(root, path), "utf8");
  return { git, commit, run, apply, contents, baseline, write };
}

const button = "frontend/src/metabase/ui/button.ts";
const draft = (text = "Fix Button focus.", sources = [0]) =>
  JSON.stringify({ outcome: "release", bullets: [{ text, sources }] });

test("uses the pinned source and tagged manifest and includes only relevant paths", (t) => {
  const { git, commit, run, baseline } = fixture(t);
  assert.match(
    run("draft-changelog", baseline, "minor").stderr,
    /Cannot verify/,
  );
  git("tag", "ui-v0.1.1");
  const fix = commit(button, "button", "Update Button (#42)");
  commit(
    "frontend/src/metabase/ui/button.unit.spec.tsx",
    "test",
    "Test Button",
  );
  commit(
    "frontend/src/metabase/ui/button.stories.tsx",
    "story",
    "Button story",
  );
  const shared = commit(
    "frontend/src/metabase/utils/color-scheme.ts",
    "color",
    "Fix the shared color scheme",
  );
  const sha = commit("src/unrelated.clj", "app", "Fix unrelated service");
  commit(button, "future", "Change after request");
  const result = run("draft-changelog", sha, "minor");
  assert.equal(result.status, 0, result.stderr);
  const evidence = JSON.parse(result.stdout);
  assert.equal(evidence.source, sha);
  assert.equal(evidence.baseline, baseline);
  assert.equal(evidence.tag, "ui-v0.1.1");
  assert.equal(evidence.target, "0.2.0");
  assert.deepEqual(
    evidence.sources.map(({ sha, paths }) => [sha, paths]),
    [
      [shared, ["frontend/src/metabase/utils/color-scheme.ts"]],
      [fix, [button]],
    ],
  );
});

test("includes changes limited to shared PostCSS and SVGO configuration", (t) => {
  const { git, commit, run } = fixture(t);
  git("tag", "ui-v0.1.1");
  const postcss = "postcss.config.js";
  const svgo = "frontend/build/shared/rspack/svgo-config.js";
  const postcssCommit = commit(postcss, "postcss settings", "Update PostCSS");
  const svgoCommit = commit(svgo, "svgo settings", "Update SVGO");
  const result = run("draft-changelog", svgoCommit, "patch");
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(
    JSON.parse(result.stdout).sources.map(({ sha, paths }) => [sha, paths]),
    [
      [svgoCommit, [svgo]],
      [postcssCommit, [postcss]],
    ],
  );
});

test("rejects an unrelated tag or a mismatched tagged version", (t) => {
  const { git, commit, run, baseline } = fixture(t);
  const wrong = commit(manifest, '{"version":"0.1.0"}', "Different version");
  const source = commit(manifest, original, "Back to stable");
  git("tag", "ui-v0.1.1", wrong);
  assert.match(
    run("draft-changelog", source, "patch").stderr,
    /does not match/,
  );
  git("tag", "-f", "ui-v0.1.1", source);
  assert.match(
    run("draft-changelog", baseline, "patch").stderr,
    /Cannot verify/,
  );
});

for (const [kind, version] of [
  ["patch", "0.1.2"],
  ["minor", "0.2.0"],
  ["major", "1.0.0"],
]) {
  test(`applies and verifies a version-only ${kind} bump and a dated, cited entry`, (t) => {
    const { git, commit, contents, apply, write } = fixture(t);
    git("tag", "ui-v0.1.1");
    const source = commit(button, "fix", "Fix Button focus (#42)");
    const result = apply(source, kind, draft());
    assert.equal(result.status, 0, result.stderr);
    assert.equal(contents(manifest), original.replace("0.1.1", version));
    const date = new Date().toISOString().slice(0, 10);
    assert.equal(
      contents(changelog),
      `# Changelog\n\n## ${version} (${date})\n\n- Fix Button focus. ([${source.slice(0, 7)}](https://github.com/metabase/metabase/commit/${source}))\n\n${history.slice(13)}`,
    );
    git("add", manifest, changelog);
    git("commit", "-qm", "Prepare release");
    assert.equal(apply(source, kind, draft(), "verify").status, 0);
    write(button, "unapproved");
    assert.notEqual(apply(source, kind, draft(), "verify").status, 0);
  });
}

test("stops without writing for explicit no change and rejects missing or invalid drafts", (t) => {
  const { git, commit, contents, apply } = fixture(t);
  git("tag", "ui-v0.1.1");
  const source = commit(button, "fix", "Fix Button focus");
  for (const invalid of [
    "",
    draft("Invented change.", [9]),
    draft("Visit https://example.com"),
    draft("Use [this]"),
    draft(" "),
    '{"outcome":"release","bullets":[]}',
  ]) {
    const result = apply(source, "minor", invalid);
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /Invalid changelog draft/);
  }
  const result = apply(source, "minor", '{"outcome":"no-change"}');
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /No consumer-facing changes/);
  assert.equal(contents(manifest), original);
  assert.equal(contents(changelog), history);
  assert.equal(git("status", "--porcelain"), "");
});

test("replays source selection through the pre-0.2.0 commit", (t) => {
  const sha = "7ff87b5eb854b2aef9e7620d902106d60b40d562";
  const root = join(import.meta.dirname, "../..");
  const available = spawnSync(
    "git",
    ["merge-base", "--is-ancestor", "ui-v0.1.1", sha],
    { cwd: root },
  );
  if (available.status !== 0) {
    t.skip("The historical tag and commit are not available in this checkout");
    return;
  }
  const result = spawnSync(
    process.execPath,
    [
      "--experimental-strip-types",
      "bin/ui-package/draft-changelog.mjs",
      sha,
      "minor",
    ],
    { cwd: root, encoding: "utf8" },
  );
  assert.equal(result.status, 0, result.stderr);
  const { sources, tag, target } = JSON.parse(result.stdout);
  assert.equal(tag, "ui-v0.1.1");
  assert.equal(target, "0.2.0");
  for (const [prefix, path] of [
    ["f4d59754689", /Toast/],
    ["0eafe533d7e", /vite\.config/],
    ["0eafe533d7e", /MetabaseUIProvider/],
    ["dc31c845ac7", /package\.json/],
    ["a4ba58e4c2a", /package\.json/],
  ]) {
    assert.ok(
      sources
        .find(({ sha }) => sha.startsWith(prefix))
        ?.paths.some((file) => path.test(file)),
      `${prefix} ${path}`,
    );
  }
  assert.ok(!sources.some(({ sha }) => sha.startsWith("21978335c29")));
});
