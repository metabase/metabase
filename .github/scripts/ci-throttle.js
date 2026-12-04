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

module.exports = {
  CI_THROTTLED_CHECK_NAME,
  DEFAULT_THROTTLE_N,
  crossedMultiple,
  decideThrottle,
  parseThrottleN,
};
