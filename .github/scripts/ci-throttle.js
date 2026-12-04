// Deterministic every-N slow-mode throttle for master CI push runs.
//
// Consumed by .github/workflows/test.gate.yml via actions/github-script.
// Kept dependency-free CommonJS so github-script can require() it directly
// without installing packages.

const CI_THROTTLED_CHECK_NAME = "CI Throttled";

// Only master is eligible for throttling for now; release branches must run
// CI on every commit.
function isEligibleBranch(branch) {
  return branch === "master";
}

function parseThrottleN(rawConfig, branch) {
  if (!isEligibleBranch(branch)) return null;
  if (typeof rawConfig !== "string" || !rawConfig.trim()) return null;

  let parsed;
  try {
    parsed = JSON.parse(rawConfig);
  } catch {
    return null;
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return null;
  }

  const value = parsed[branch];
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 2) {
    return null;
  }

  return value;
}

// Compute this push run's 1-based rank among all push runs of `Run tests` on
// the branch. Subtracting runs with a strictly higher `run_number` handles
// concurrent bursts where multiple pushes land before any gate finishes.
function computePushRank(totalCount, runs, currentRunNumber) {
  const newerCount = (runs || []).filter(
    (r) => typeof r.run_number === "number" && r.run_number > currentRunNumber,
  ).length;
  return Math.max(1, totalCount - newerCount);
}

function decideThrottle({
  rawConfig,
  branch,
  eventName,
  runAttempt,
  totalCount,
  runs,
  currentRunNumber,
}) {
  if (eventName !== "push") {
    return { throttle: false, reason: "not-push", n: null, rank: null };
  }
  if (!isEligibleBranch(branch)) {
    return {
      throttle: false,
      reason: "branch-not-eligible",
      n: null,
      rank: null,
    };
  }
  if (Number(runAttempt) > 1) {
    return { throttle: false, reason: "manual-rerun", n: null, rank: null };
  }

  const n = parseThrottleN(rawConfig, branch);
  if (n === null) {
    return { throttle: false, reason: "disabled", n: null, rank: null };
  }

  const rank = computePushRank(totalCount, runs, currentRunNumber);
  if (rank % n === 0) {
    return { throttle: false, reason: "every-n-selected", n, rank };
  }

  return { throttle: true, reason: "throttled", n, rank };
}

module.exports = {
  CI_THROTTLED_CHECK_NAME,
  computePushRank,
  decideThrottle,
  parseThrottleN,
};
