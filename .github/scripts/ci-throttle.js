// Deterministic every-N slow-mode throttle for master CI push runs.
//
// Consumed by .github/workflows/test.gate.yml via actions/github-script.
// Kept dependency-free CommonJS so github-script can require() it directly
// without installing packages.

const CI_THROTTLED_CHECK_NAME = "CI Throttled";
const DEFAULT_THROTTLE_N = 3;

// Only master is eligible for throttling for now; release branches must run
// CI on every commit.
function isEligibleBranch(branch) {
  return branch === "master";
}

function parseThrottleN(rawConfig, branch) {
  if (!isEligibleBranch(branch)) {
    return null;
  }
  if (typeof rawConfig !== "string" || !rawConfig.trim()) {
    return null;
  }

  let parsed;
  try {
    parsed = JSON.parse(rawConfig);
  } catch {
    return null;
  }

  // Shorthand: `true` enables master throttling with the default N (3).
  if (parsed === true) {
    return DEFAULT_THROTTLE_N;
  }

  // Shorthand: a plain integer >= 2 applies directly to master.
  if (typeof parsed === "number") {
    return Number.isSafeInteger(parsed) && parsed >= 2 ? parsed : null;
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return null;
  }

  // Shorthand: empty object `{}` enables master throttling with the default N (3).
  if (Object.keys(parsed).length === 0) {
    return DEFAULT_THROTTLE_N;
  }

  const value = parsed[branch];
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 2) {
    return null;
  }

  return value;
}

// True when pushing from `beforeCount` to `headCount` crosses a multiple of N
// (or, when `beforeCount` is unavailable/invalid, when `headCount` itself is a
// multiple of N). Deterministic per commit, immune to workflow-run retention
// pruning and concurrent-burst API lag.
function crossedMultiple(beforeCount, headCount, n) {
  if (
    typeof beforeCount === "number" &&
    Number.isSafeInteger(beforeCount) &&
    beforeCount >= 0 &&
    beforeCount < headCount
  ) {
    return Math.floor(headCount / n) > Math.floor(beforeCount / n);
  }
  return headCount % n === 0;
}

function decideThrottle({
  rawConfig,
  branch,
  eventName,
  runAttempt,
  beforeCount,
  headCount,
}) {
  if (eventName !== "push") {
    return { throttle: false, reason: "not-push", n: null, headCount: null };
  }
  if (!isEligibleBranch(branch)) {
    return {
      throttle: false,
      reason: "branch-not-eligible",
      n: null,
      headCount: null,
    };
  }
  if (Number(runAttempt) > 1) {
    return {
      throttle: false,
      reason: "manual-rerun",
      n: null,
      headCount: null,
    };
  }

  const n = parseThrottleN(rawConfig, branch);
  if (n === null) {
    return { throttle: false, reason: "disabled", n: null, headCount: null };
  }

  if (
    typeof headCount !== "number" ||
    !Number.isSafeInteger(headCount) ||
    headCount <= 0
  ) {
    return {
      throttle: false,
      reason: "missing-commit-count",
      n,
      headCount: null,
    };
  }

  if (crossedMultiple(beforeCount, headCount, n)) {
    return { throttle: false, reason: "every-n-selected", n, headCount };
  }

  return { throttle: true, reason: "throttled", n, headCount };
}

async function runThrottle({ github, context, core, env }) {
  const zeroSha = "0000000000000000000000000000000000000000";
  const beforeSha =
    env.BEFORE_SHA && env.BEFORE_SHA !== zeroSha ? env.BEFORE_SHA : null;

  const query = beforeSha
    ? `query($owner: String!, $repo: String!, $head: String!, $before: String!) {
        repository(owner: $owner, name: $repo) {
          head: object(expression: $head) { ... on Commit { history { totalCount } } }
          before: object(expression: $before) { ... on Commit { history { totalCount } } }
        }
      }`
    : `query($owner: String!, $repo: String!, $head: String!) {
        repository(owner: $owner, name: $repo) {
          head: object(expression: $head) { ... on Commit { history { totalCount } } }
        }
      }`;

  const gql = await github.graphql(query, {
    owner: context.repo.owner,
    repo: context.repo.repo,
    head: context.sha,
    ...(beforeSha ? { before: beforeSha } : {}),
  });

  const headCount = gql?.repository?.head?.history?.totalCount ?? null;
  const beforeCount = gql?.repository?.before?.history?.totalCount ?? null;

  const decision = decideThrottle({
    rawConfig: env.CI_THROTTLE_CONFIG,
    branch: env.REF_NAME,
    eventName: context.eventName,
    runAttempt: Number(env.RUN_ATTEMPT),
    beforeCount,
    headCount,
  });
  core.info(`throttle decision: ${JSON.stringify(decision)}`);

  if (!decision.throttle) {
    core.setOutput("verdict", "");
    return;
  }

  const dryRun = env.CI_THROTTLE_DRY_RUN === "true";
  if (dryRun) {
    await github.rest.checks.create({
      ...context.repo,
      name: CI_THROTTLED_CHECK_NAME,
      head_sha: context.sha,
      status: "completed",
      conclusion: "neutral",
      output: {
        title: `CI would be skipped (dry run, every ${decision.n} commits on ${env.REF_NAME})`,
        summary:
          `Commit #${decision.headCount} on \`${env.REF_NAME}\` would have been skipped under slow-mode throttling ` +
          `(running 1 of every ${decision.n} commits). \`CI_THROTTLE_DRY_RUN=true\`, so full CI is still running.`,
      },
    });
    core.setOutput("verdict", "");
    return;
  }

  await github.rest.checks.create({
    ...context.repo,
    name: CI_THROTTLED_CHECK_NAME,
    head_sha: context.sha,
    status: "completed",
    conclusion: "skipped",
    external_id: String(context.runId),
    output: {
      title: `CI skipped by slow-mode throttle (every ${decision.n} commits on ${env.REF_NAME})`,
      summary:
        `Commit #${decision.headCount} on \`${env.REF_NAME}\` was skipped under slow-mode throttling ` +
        `(running 1 of every ${decision.n} commits).\n\n` +
        `To run full CI on this commit, click **Re-run all jobs** in GitHub Actions ` +
        `or **Run CI** in CI Conductor.`,
    },
  });

  core.setOutput("verdict", "throttle-skip");

  await github.rest.actions.cancelWorkflowRun({
    ...context.repo,
    run_id: context.runId,
  });
  // Never report success if GitHub fails to cancel the skipped run.
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 5_000));
  }
  core.setFailed(
    "Timed out waiting for GitHub to cancel throttled workflow run.",
  );
}

async function applyMasterThrottle(args) {
  try {
    await runThrottle(args);
  } catch (error) {
    if (args.env.CI_THROTTLE_DRY_RUN !== "true") {
      throw error;
    }
    args.core.warning(`CI throttle dry run unavailable: ${error.message}`);
  }
}

module.exports = {
  applyMasterThrottle,
  CI_THROTTLED_CHECK_NAME,
  DEFAULT_THROTTLE_N,
  crossedMultiple,
  decideThrottle,
  parseThrottleN,
};
