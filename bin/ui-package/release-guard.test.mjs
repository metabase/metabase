import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import process from "node:process";
import { test } from "node:test";

const repo = "metabase/metabase";
const origin = `https://github.com/${repo}.git`;
const manifest = "frontend/ui-package/package.json";
const created = "2026-12-15T10:00:00Z";
const started = "2026-12-15T11:00:00Z";
const branch = "agent/current-task/ui-release-81234-0.2.0";
const labels = [".Team/DevEx", "ui-release-trigger"].map((name) => ({ name }));

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), "ui-release-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const clone = join(root, "clone");
  const remote = join(root, "remote");
  mkdirSync(remote);
  const gitEnv = { ...process.env, GIT_ALLOW_PROTOCOL: "file" };
  const git = (cwd, ...args) =>
    execFileSync("git", args, {
      cwd,
      env: gitEnv,
      stdio: "pipe",
      encoding: "utf8",
    }).trim();
  git(remote, "init", "-qb", "master");
  git(remote, "config", "user.name", "Test");
  git(remote, "config", "user.email", "test@example.com");
  function commit(path, contents) {
    mkdirSync(join(remote, path, ".."), { recursive: true });
    writeFileSync(join(remote, path), contents);
    git(remote, "add", path);
    git(remote, "commit", "-qm", `Update ${path}`);
    return git(remote, "rev-parse", "HEAD");
  }
  writeFileSync(join(remote, "README.md"), "Release test");
  mkdirSync(join(remote, "frontend/ui-package"), { recursive: true });
  writeFileSync(
    join(remote, "frontend/ui-package/CHANGELOG.md"),
    "# Changelog\n\n## 0.1.1 (2026-11-01)\n\n- Earlier notes.\n",
  );
  git(remote, "add", ".");
  commit(manifest, '{"version":"0.1.1"}\n');
  git(remote, "tag", "ui-v0.1.1");
  const source = commit("frontend/ui-package/src/Button.tsx", "new Button");
  git(root, "clone", "-q", remote, clone);
  git(clone, "remote", "set-url", "origin", origin);
  git(clone, "config", `url.file://${remote}.insteadOf`, origin);
  git(clone, "switch", "--detach", source);
  const run = {
    id: 81234,
    run_attempt: 2,
    head_sha: source,
    head_branch: "master",
    created_at: created,
    event: "workflow_dispatch",
    path: ".github/workflows/ui-package-version-bump-pr.yml",
    display_title: "UI Package Version Bump (minor)",
    status: "completed",
    conclusion: "success",
    repository: { full_name: repo },
    head_repository: { full_name: repo },
  };
  const execute = (script, args, env, preload) =>
    spawnSync(
      process.execPath,
      [
        "--experimental-strip-types",
        ...preload,
        join(import.meta.dirname, script),
        ...args,
      ],
      { cwd: clone, env: { ...gitEnv, ...env }, encoding: "utf8" },
    );
  const draftPath = join(root, "draft.json");
  const guard = ({
    mode = "entry",
    open = [],
    next,
    closed = [],
    taskId = "current-task",
    record = run,
    attemptRecord = run,
    fail = false,
  } = {}) => {
    const mock = `globalThis.fetch = async (input, options) => {
      const url = new URL(input);
      if (url.origin !== 'https://api.github.com' || !url.pathname.startsWith('/repos/metabase/metabase/') || options.method || new Headers(options.headers).has('authorization')) throw Error('Unexpected request');
      if (url.pathname.endsWith('/actions/runs/81234')) return Response.json(${JSON.stringify(record)});
      if (url.pathname.endsWith('/actions/runs/81234/attempts/2')) return Response.json(${JSON.stringify(attemptRecord)});
      if (!url.pathname.endsWith('/pulls')) throw Error('Unexpected endpoint');
      if (${fail}) return new Response(null, {status: 403});
      if (url.searchParams.get('state') === 'closed') return Response.json(${JSON.stringify(closed)});
      if (${!!next} && url.searchParams.get('page') === '1') return Response.json(${JSON.stringify(open)}, {headers: {link: '<https://api.github.com/repos/metabase/metabase/pulls?state=open&page=2>; rel="next"'}});
      return Response.json(${JSON.stringify(next ?? open)});
    };`;
    const result = execute(
      "release-guard.mjs",
      [mode, source, "minor", "81234", "2", draftPath],
      { TASK_ID: taskId },
      ["--import", `data:text/javascript,${encodeURIComponent(mock)}`],
    );
    assert.ok(result.stdout, result.stderr);
    return { ...JSON.parse(result.stdout), exit: result.status };
  };
  const apply = (draft) => {
    writeFileSync(draftPath, draft);
    return execute(
      "bump-version.mjs",
      ["apply", source, "minor", draftPath, repo],
      {},
      [],
    );
  };
  return {
    commit,
    guard,
    apply,
    run,
    commitRelease: () => {
      git(clone, "switch", "-c", branch);
      git(clone, "add", "frontend/ui-package");
      git(
        clone,
        "-c",
        "user.name=Test",
        "-c",
        "user.email=test@example.com",
        "commit",
        "-qm",
        "Prepare release",
      );
      return git(clone, "rev-parse", "HEAD");
    },
    setDefaultBranch: (name) =>
      git(remote, "symbolic-ref", "HEAD", `refs/heads/${name}`),
    addBranch: (name) => git(remote, "branch", name, "master"),
    pushedCommit: () =>
      git(remote, "rev-parse", "--verify", `refs/heads/${branch}`),
    pushedBranches: () => git(remote, "branch", "--list", "agent/*"),
    workingTree: () => git(clone, "status", "--porcelain"),
  };
}

function pr({
  ref = "agent/previous-task/ui-release-74567-0.2.0",
  draft = true,
  number = 42,
  head = repo,
  applied = [],
  at = started,
} = {}) {
  return {
    number,
    draft,
    labels: applied,
    created_at: at,
    head: { ref, repo: { full_name: head } },
    base: { ref: "master", repo: { full_name: repo } },
  };
}

test("a queued request can proceed after no change or a rejected draft leaves no PR", (t) => {
  const { guard, apply, workingTree } = fixture(t);
  assert.deepEqual(guard(), { status: "proceed", branch, exit: 0 });
  const empty = apply('{"outcome":"no-change"}');
  assert.equal(empty.stdout.trim(), "No consumer-facing changes");
  assert.deepEqual(guard(), { status: "proceed", branch, exit: 0 });
  assert.notEqual(apply('{"outcome":"release","bullets":[]}').status, 0);
  assert.equal(workingTree(), "");
  assert.deepEqual(guard(), { status: "proceed", branch, exit: 0 });
});

test("links the same version without mutating an unlabeled draft or a ready PR", (t) => {
  const { guard } = fixture(t);
  const result = guard({
    open: [pr({ head: "contributor/metabase" })],
    next: [pr()],
  });
  assert.equal(result.status, "existing");
  assert.equal(result.url, `https://github.com/${repo}/pull/42`);
  assert.deepEqual(result.missing, [
    ".Team/DevEx",
    "ui-release-trigger",
    "Mark ready for review",
  ]);
  assert.match(result.next, /close the draft unmerged/);
  assert.notEqual(result.exit, 0);
  const ready = guard({ open: [pr({ draft: false, applied: labels })] });
  assert.equal(ready.status, "existing");
  assert.deepEqual(ready.missing, []);
  assert.notEqual(ready.exit, 0);
});

test("links a conflicting bump and a closed PR from the original run", (t) => {
  const { guard } = fixture(t);
  const other = pr({ ref: "agent/other-task/ui-release-74567-0.1.2" });
  assert.equal(guard({ open: [other] }).status, "conflict");
  const closed = guard({
    open: [other],
    closed: [
      pr({ ref: "agent/previous-task/ui-release-81234-0.2.0", number: 43 }),
    ],
  });
  assert.equal(closed.status, "closed");
  assert.equal(closed.url, `https://github.com/${repo}/pull/43`);
  assert.notEqual(closed.exit, 0);
});

test("checks minimal run and attempt responses and pushes the verified commit to its task branch", (t) => {
  const { guard, apply, commitRelease, run, pushedCommit } = fixture(t);
  assert.deepEqual(guard(), { status: "proceed", branch, exit: 0 });
  const earlierAttempt = { record: { ...run, run_attempt: 3 } };
  assert.deepEqual(guard(earlierAttempt), {
    status: "proceed",
    branch,
    exit: 0,
  });
  const result = apply(
    '{"outcome":"release","bullets":[{"text":"Adds Button.","sources":[0]}]}',
  );
  assert.equal(result.status, 0, result.stderr);
  const commit = commitRelease();
  assert.deepEqual(guard({ ...earlierAttempt, mode: "push" }), {
    status: "pushed",
    branch,
    exit: 0,
  });
  assert.equal(pushedCommit(), commit);
});

test("blocks entry and leaves the remote unchanged if its default branch is wrong or missing", (t) => {
  const {
    guard,
    apply,
    commitRelease,
    setDefaultBranch,
    addBranch,
    pushedBranches,
  } = fixture(t);
  addBranch("main");
  for (const name of ["main", "missing"]) {
    setDefaultBranch(name);
    const result = guard();
    assert.equal(result.status, "blocked");
    assert.match(result.reason, /default branch.*master/);
    assert.notEqual(result.exit, 0);
  }
  setDefaultBranch("master");
  assert.equal(guard().status, "proceed");
  const result = apply(
    '{"outcome":"release","bullets":[{"text":"Adds Button.","sources":[0]}]}',
  );
  assert.equal(result.status, 0, result.stderr);
  commitRelease();
  for (const name of ["main", "missing"]) {
    setDefaultBranch(name);
    const stopped = guard({ mode: "push" });
    assert.equal(stopped.status, "blocked");
    assert.match(stopped.reason, /default branch.*master/);
    assert.notEqual(stopped.exit, 0);
    assert.equal(pushedBranches(), "");
  }
});

test("rechecks PR state immediately before push", (t) => {
  const { guard, apply, commitRelease, pushedBranches } = fixture(t);
  assert.equal(guard().status, "proceed");
  const result = apply(
    '{"outcome":"release","bullets":[{"text":"Adds Button.","sources":[0]}]}',
  );
  assert.equal(result.status, 0, result.stderr);
  commitRelease();
  const stopped = guard({ mode: "push", open: [pr()] });
  assert.equal(stopped.status, "existing");
  assert.notEqual(stopped.exit, 0);
  assert.equal(pushedBranches(), "");
});

test("fails closed when master advanced or required request evidence is missing", (t) => {
  const { commit, guard, run } = fixture(t);
  assert.match(guard({ taskId: "" }).reason, /task ID/);
  assert.match(
    guard({ record: { ...run, conclusion: "failure" } }).reason,
    /run/,
  );
  assert.match(guard({ fail: true }).reason, /GitHub.*403/);
  const incomplete = pr();
  delete incomplete.head.repo;
  assert.match(guard({ open: [incomplete] }).reason, /pull request/);
  commit("README.md", "unrelated update");
  assert.equal(guard().status, "proceed");
  commit(manifest, '{"version":"0.1.2"}\n');
  const stale = guard();
  assert.equal(stale.status, "blocked");
  assert.match(stale.reason, /master.*0\.1\.2/);
  assert.match(stale.next, /new request/);
});
