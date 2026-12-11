// Slow mode for master CI, used by .github/workflows/test.gate.yml. On a first-attempt push,
// CI runs when the push passes a commit count that is a multiple of N. A skipped run gets a `CI Throttled` check and
// is cancelled, so its commit does not look tested. "Re-run all jobs" runs CI in full.

import { appendFileSync } from "node:fs";

export const CI_THROTTLED_CHECK_NAME = "CI Throttled";

const CANCELLATION_TIMEOUT_MS = 90_000;

/** The throttle interval N (an integer of 2 or more), or null when throttling is off. */
export function parseThrottleInterval(raw: string | undefined): number | null {
  const interval = Number(raw);
  return Number.isSafeInteger(interval) && interval >= 2 ? interval : null;
}

/**
 * True when the push from `beforeCount` to `headCount` commits passes no multiple of `interval`.
 * A push of several commits that passes a multiple runs CI on its head. Without a usable
 * `beforeCount` (a new branch, or a force push), CI runs.
 */
export function shouldThrottle({
  interval,
  headCount,
  beforeCount,
}: {
  interval: number;
  headCount: number;
  beforeCount: number | null;
}): boolean {
  if (beforeCount === null || beforeCount >= headCount) {
    return false;
  }
  return (
    Math.floor(headCount / interval) === Math.floor(beforeCount / interval)
  );
}

function requireEnv(name: string): string {
  const value = process.env[name];
  if (!value) {
    throw new Error(`${name} is required`);
  }
  return value;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

async function githubRequest(
  path: string,
  init: { method: "POST"; body?: unknown },
): Promise<unknown> {
  const apiUrl = process.env.GITHUB_API_URL ?? "https://api.github.com";
  const response = await fetch(`${apiUrl}/${path}`, {
    method: init.method,
    headers: {
      Accept: "application/vnd.github+json",
      Authorization: `Bearer ${requireEnv("GITHUB_TOKEN")}`,
    },
    body: init.body === undefined ? undefined : JSON.stringify(init.body),
  });
  if (!response.ok) {
    throw new Error(
      `GitHub API error ${response.status} for ${path}: ${await response.text()}`,
    );
  }
  return response.status === 204 ? null : response.json();
}

type CommitCounts = { headCount: number; beforeCount: number | null };

function readHistoryCount(commit: unknown): number | null {
  const count =
    isRecord(commit) && isRecord(commit.history)
      ? commit.history.totalCount
      : undefined;
  return typeof count === "number" && Number.isSafeInteger(count) && count >= 1
    ? count
    : null;
}

/**
 * The number of commits reachable from the head and the `before` commit, each included.
 * `beforeCount` is null when the response has no `before` commit.
 */
export function readCommitCounts(response: unknown): CommitCounts {
  const repository =
    isRecord(response) && isRecord(response.data)
      ? response.data.repository
      : undefined;
  const headCount = isRecord(repository)
    ? readHistoryCount(repository.head)
    : null;
  if (!isRecord(repository) || headCount === null) {
    throw new Error(
      `Unexpected commit history response: ${JSON.stringify(response)}`,
    );
  }
  return { headCount, beforeCount: readHistoryCount(repository.before) };
}

const ZERO_SHA = /^0+$/;

async function fetchCommitCounts({
  repository,
  sha,
  beforeSha,
}: {
  repository: string;
  sha: string;
  beforeSha: string | undefined;
}): Promise<CommitCounts> {
  const [owner, name] = repository.split("/");
  const hasBefore = beforeSha !== undefined && !ZERO_SHA.test(beforeSha);
  const history = "... on Commit { history { totalCount } }";
  const response = await githubRequest("graphql", {
    method: "POST",
    body: {
      query: `query($owner: String!, $name: String!, $sha: GitObjectID!${hasBefore ? ", $before: GitObjectID!" : ""}) {
        repository(owner: $owner, name: $name) {
          head: object(oid: $sha) { ${history} }
          ${hasBefore ? `before: object(oid: $before) { ${history} }` : ""}
        }
      }`,
      variables: { owner, name, sha, ...(hasBefore && { before: beforeSha }) },
    },
  });
  return readCommitCounts(response);
}

async function main() {
  const interval = parseThrottleInterval(process.env.CI_THROTTLE_INTERVAL);
  if (interval === null) {
    console.log("CI throttling is off.");
    return;
  }

  const repository = requireEnv("GITHUB_REPOSITORY");
  const sha = requireEnv("GITHUB_SHA");
  const runId = requireEnv("GITHUB_RUN_ID");
  const { headCount, beforeCount } = await fetchCommitCounts({
    repository,
    sha,
    beforeSha: process.env.BEFORE_SHA,
  });
  const push = `Push to commit #${headCount} (from #${beforeCount ?? "?"})`;

  if (!shouldThrottle({ interval, headCount, beforeCount })) {
    console.log(`${push} runs CI (every ${interval} commits).`);
    return;
  }

  console.log(`${push} is throttled (every ${interval} commits).`);
  await githubRequest(`repos/${repository}/check-runs`, {
    method: "POST",
    body: {
      name: CI_THROTTLED_CHECK_NAME,
      head_sha: sha,
      status: "completed",
      conclusion: "skipped",
      // CI Conductor reruns this workflow run to test the commit.
      external_id: runId,
      output: {
        title: `CI skipped by slow mode (CI runs every ${interval} commits)`,
        summary:
          "To run CI on this commit, click **Re-run all jobs** on the workflow run, or **Run CI** in CI Conductor.",
      },
    },
  });
  appendFileSync(requireEnv("GITHUB_OUTPUT"), "verdict=force-skip\n");
  await githubRequest(`repos/${repository}/actions/runs/${runId}/cancel`, {
    method: "POST",
  });

  // With every suite skipped, the run would otherwise finish as a success before the
  // cancellation lands. This step stays alive until GitHub cancels it.
  await new Promise((resolve) => setTimeout(resolve, CANCELLATION_TIMEOUT_MS));
  throw new Error("GitHub did not cancel the throttled workflow run in time.");
}

if (require.main === module) {
  main().catch((error: unknown) => {
    console.error(error);
    process.exit(1);
  });
}
