import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import process from "node:process";
import { test } from "node:test";
import { URL } from "node:url";

import yaml from "js-yaml";

const workflow = yaml.load(
  readFileSync(
    new URL(
      "../../.github/workflows/ui-package-version-bump-pr.yml",
      import.meta.url,
    ),
    "utf8",
  ),
);
const sha = "a".repeat(40);
const url = "https://agents.example.com/tasks?namespace=ui-release";

function submit(overrides = {}) {
  const steps = Object.values(workflow.jobs).flatMap(({ steps }) => steps);
  const step = steps.find(({ name }) => name === "Submit release request");
  assert.ok(step);
  const root = mkdtempSync(join(tmpdir(), "ui-release-summary-"));
  try {
    const summary = join(root, "summary.md");
    writeFileSync(summary, "");
    const result = spawnSync("bash", ["-e", "-u", "-c", step.run], {
      encoding: "utf8",
      env: {
        PATH: process.env.PATH,
        GITHUB_EVENT_NAME: "workflow_dispatch",
        GITHUB_REPOSITORY: "metabase/metabase",
        GITHUB_REF: "refs/heads/master",
        GITHUB_RUN_ID: "85234",
        GITHUB_RUN_ATTEMPT: "2",
        GITHUB_SHA: sha,
        GITHUB_STEP_SUMMARY: summary,
        TASK_LIST_URL: url,
        BUMP: "minor",
        ...overrides,
      },
    });
    return { ...result, summary: readFileSync(summary, "utf8") };
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test("submits each supported bump and reports request identity and missing delivery recovery", () => {
  assert.equal(
    workflow["run-name"],
    "UI Package Version Bump (${{ inputs.bump }})",
  );
  assert.deepEqual(Object.keys(workflow.on.workflow_dispatch.inputs), ["bump"]);
  assert.deepEqual(workflow.permissions, {});
  for (const bump of ["patch", "minor", "major"]) {
    const result = submit({ BUMP: bump });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.summary, /^## Request submitted$/m);
    for (const line of [
      "- Repository: `metabase/metabase`",
      "- Run ID: `85234`",
      "- Attempt: `2`",
      `- Bump: \`${bump}\``,
      `- Source commit: \`${sha}\``,
    ]) {
      assert.ok(result.summary.split("\n").includes(line), line);
    }
    assert.ok(result.summary.includes(`[release task list](${url})`));
    assert.match(
      result.summary,
      /Submission does not mean a pull request exists/,
    );
    assert.match(result.summary, /platform owner before retrying/);
  }
});

test("fails before submission on other sources, invalid inputs or missing configuration", () => {
  for (const [key, value, reason] of [
    ["GITHUB_EVENT_NAME", "push", /manual/],
    ["GITHUB_REPOSITORY", "other/metabase", /metabase\/metabase/],
    ["GITHUB_REF", "refs/heads/feature", /master/],
    ["GITHUB_REF", "refs/tags/master", /master/],
    ["BUMP", "custom", /bump/],
    ["GITHUB_RUN_ID", "0", /metadata/],
    ["GITHUB_RUN_ATTEMPT", "", /metadata/],
    ["GITHUB_SHA", "master", /metadata/],
    ["TASK_LIST_URL", "", /UI_RELEASE_TASK_LIST_URL/],
    [
      "TASK_LIST_URL",
      "https://example.com/a) [fake]",
      /UI_RELEASE_TASK_LIST_URL/,
    ],
  ]) {
    const result = submit({ [key]: value });
    assert.notEqual(result.status, 0, key);
    assert.match(result.stderr, reason);
    if (key === "TASK_LIST_URL") {
      assert.match(
        result.summary,
        /Release requests are disabled.*UI_RELEASE_TASK_LIST_URL after rehearsal/,
      );
      assert.doesNotMatch(result.summary, /Request submitted/);
    } else {
      assert.equal(result.summary, "", key);
    }
  }
});
