// Slow mode for master CI, used by .github/workflows/test.gate.yml. On a first-attempt push,
// only every Nth master commit runs the suites. A skipped run gets a `CI Throttled` check and
// is cancelled, so its commit does not look tested. "Re-run all jobs" runs CI in full.

import { appendFileSync } from "node:fs";

export const CI_THROTTLED_CHECK_NAME = "CI Throttled";

const CANCELLATION_TIMEOUT_MS = 90_000;

/** The throttle interval N (an integer of 2 or more), or null when throttling is off. */
export function parseThrottleInterval(raw: string | undefined): number | null {
  const interval = Number(raw);
  return Number.isSafeInteger(interval) && interval >= 2 ? interval : null;
}

/** True unless the commit is one of every `interval` commits on the branch. */
export function shouldThrottle({
  interval,
  commitCount,
}: {
  interval: number;
  commitCount: number;
}): boolean {
  return commitCount % interval !== 0;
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

/** The number of commits reachable from `sha`, the commit included. */
export function readCommitCount(response: unknown): number {
  const count =
    isRecord(response) &&
    isRecord(response.data) &&
    isRecord(response.data.repository) &&
    isRecord(response.data.repository.object) &&
    isRecord(response.data.repository.object.history)
      ? response.data.repository.object.history.totalCount
      : undefined;
  if (typeof count !== "number" || !Number.isSafeInteger(count) || count < 1) {
    throw new Error(
      `Unexpected commit history response: ${JSON.stringify(response)}`,
    );
  }
  return count;
}

async function fetchCommitCount({
  repository,
  sha,
}: {
  repository: string;
  sha: string;
}): Promise<number> {
  const [owner, name] = repository.split("/");
  const response = await githubRequest("graphql", {
    method: "POST",
    body: {
      query: `query($owner: String!, $name: String!, $sha: GitObjectID!) {
        repository(owner: $owner, name: $name) {
          object(oid: $sha) { ... on Commit { history { totalCount } } }
        }
      }`,
      variables: { owner, name, sha },
    },
  });
  return readCommitCount(response);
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
  const commitCount = await fetchCommitCount({ repository, sha });

  if (!shouldThrottle({ interval, commitCount })) {
    console.log(`Commit #${commitCount} runs CI (1 of every ${interval}).`);
    return;
  }

  console.log(`Commit #${commitCount} is throttled (1 of every ${interval}).`);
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
        title: `CI skipped by slow mode (1 of every ${interval} commits)`,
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
