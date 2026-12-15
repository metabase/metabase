import { spawnSync } from "child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "fs";
import { tmpdir } from "os";
import { join } from "path";

import { load } from "js-yaml";

// The workflow defines the dispatch inputs and the submission step used here.
const workflow = load(
  readFileSync(
    join(__dirname, "../workflows/ui-package-version-bump-pr.yml"),
    "utf8",
  ),
) as {
  "run-name": string;
  permissions: Record<string, string>;
  on: { workflow_dispatch: { inputs: Record<string, unknown> } };
  jobs: Record<string, { steps: { name: string; run?: string }[] }>;
};
const submit = Object.values(workflow.jobs)
  .flatMap(({ steps }) => steps)
  .find(({ name }) => name === "Submit release request")?.run;
const SOURCE = "a".repeat(40);
const TASK_LIST_URL = "https://agents.example.com/tasks?namespace=ui-release";

function simulateSubmission(overrides: NodeJS.ProcessEnv = {}) {
  if (!submit) {
    throw new Error("Release workflow is missing the submission step");
  }
  const cwd = mkdtempSync(join(tmpdir(), "ui-release-summary-"));
  try {
    const summaryPath = join(cwd, "summary.md");
    writeFileSync(summaryPath, "");
    const result = spawnSync("bash", ["-e", "-o", "pipefail", "-c", submit], {
      cwd,
      encoding: "utf8",
      env: {
        PATH: process.env.PATH,
        GITHUB_EVENT_NAME: "workflow_dispatch",
        GITHUB_REPOSITORY: "metabase/metabase",
        GITHUB_REF: "refs/heads/master",
        GITHUB_SHA: SOURCE,
        GITHUB_STEP_SUMMARY: summaryPath,
        TASK_LIST_URL,
        BUMP: "minor",
        ...overrides,
      },
    });
    return { ...result, summary: readFileSync(summaryPath, "utf8") };
  } finally {
    rmSync(cwd, { recursive: true, force: true });
  }
}

it("accepts only a bump with the trigger title and no token permissions", () => {
  expect(workflow["run-name"]).toBe(
    "UI Package Version Bump (${{ inputs.bump }})",
  );
  expect(workflow.permissions).toEqual({});
  expect(workflow.on.workflow_dispatch.inputs).toEqual({
    bump: expect.objectContaining({
      type: "choice",
      options: ["patch", "minor", "major"],
      required: true,
    }),
  });
});

it.each(["patch", "minor", "major"])(
  "reports a %s submission and where to check its outcome",
  (bump) => {
    const result = simulateSubmission({ BUMP: bump });
    expect(result.status).toBe(0);
    expect(result.summary).toContain("## Request submitted");
    expect(result.summary).toContain(`Bump: \`${bump}\``);
    expect(result.summary).toContain(`Source commit: \`${SOURCE}\``);
    expect(result.summary).toContain(`[release task list](${TASK_LIST_URL})`);
    expect(result.summary).toMatch(
      /submission does not mean a pull request exists/i,
    );
    expect(result.summary).toMatch(
      /check for an open pull request before retrying/i,
    );
  },
);

it.each([
  ["BUMP", "custom", /bump/],
  ["GITHUB_REPOSITORY", "other/metabase", /metabase\/metabase/],
  ["GITHUB_REF", "refs/heads/feature", /master/],
  ["GITHUB_REF", "refs/tags/master", /master/],
  ["GITHUB_EVENT_NAME", "push", /manual/],
])("rejects a dispatch with %s=%s", (key, value, reason) => {
  const result = simulateSubmission({ [key]: value });
  expect(result.status).toBe(1);
  expect(result.stderr).toMatch(reason);
  expect(result.summary).not.toContain("Request submitted");
});

it.each(["", "https://example.com/a) [fake]"])(
  "reports a submission without a link for task list URL %j",
  (url) => {
    const result = simulateSubmission({ TASK_LIST_URL: url });
    expect(result.status).toBe(0);
    expect(result.summary).toContain("## Request submitted");
    expect(result.summary).toContain("Check Agents Platform for the outcome.");
    expect(result.summary).not.toContain("[release task list]");
    expect(result.summary).not.toContain("[fake]");
  },
);
