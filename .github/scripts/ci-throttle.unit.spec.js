const {
  CI_THROTTLED_CHECK_NAME,
  computePushRank,
  decideThrottle,
  parseThrottleN,
} = require("./ci-throttle");

describe("parseThrottleN", () => {
  it("parses a valid integer N >= 2 for master", () => {
    expect(parseThrottleN('{"master": 3}', "master")).toBe(3);
    expect(parseThrottleN('{"master": 2}', "master")).toBe(2);
  });

  it("returns null for empty, unset, or invalid JSON config", () => {
    expect(parseThrottleN(undefined, "master")).toBeNull();
    expect(parseThrottleN("", "master")).toBeNull();
    expect(parseThrottleN("   ", "master")).toBeNull();
    expect(parseThrottleN("not-json", "master")).toBeNull();
    expect(parseThrottleN("[]", "master")).toBeNull();
  });

  it("returns null for non-integer or N <= 1 values", () => {
    expect(parseThrottleN('{"master": 1}', "master")).toBeNull();
    expect(parseThrottleN('{"master": 0}', "master")).toBeNull();
    expect(parseThrottleN('{"master": -2}', "master")).toBeNull();
    expect(parseThrottleN('{"master": 2.5}', "master")).toBeNull();
    expect(parseThrottleN('{"master": "3"}', "master")).toBeNull();
  });

  it("enforces master-only throttling even if a release branch is configured", () => {
    expect(
      parseThrottleN('{"release-x.54.x": 3}', "release-x.54.x"),
    ).toBeNull();
    expect(parseThrottleN('{"master": 3}', "release-x.54.x")).toBeNull();
  });
});

describe("computePushRank", () => {
  it("assigns distinct consecutive 1-based ranks during concurrent bursts", () => {
    const burstRuns = [
      { run_number: 5003 },
      { run_number: 5002 },
      { run_number: 5001 },
    ];
    expect(computePushRank(1003, burstRuns, 5001)).toBe(1001);
    expect(computePushRank(1003, burstRuns, 5002)).toBe(1002);
    expect(computePushRank(1003, burstRuns, 5003)).toBe(1003);
  });

  it("returns totalCount when current run is the newest", () => {
    expect(
      computePushRank(42, [{ run_number: 99 }, { run_number: 98 }], 99),
    ).toBe(42);
  });
});

describe("decideThrottle", () => {
  it("exports the canonical check run name", () => {
    expect(CI_THROTTLED_CHECK_NAME).toBe("CI Throttled");
  });

  it("does not throttle non-push events", () => {
    expect(
      decideThrottle({
        rawConfig: '{"master": 3}',
        branch: "master",
        eventName: "pull_request",
        runAttempt: 1,
        totalCount: 10,
        runs: [{ run_number: 100 }],
        currentRunNumber: 100,
      }),
    ).toEqual({ throttle: false, reason: "not-push", n: null, rank: null });
  });

  it("does not throttle release branches", () => {
    expect(
      decideThrottle({
        rawConfig: '{"master": 3, "release-x.54.x": 3}',
        branch: "release-x.54.x",
        eventName: "push",
        runAttempt: 1,
        totalCount: 10,
        runs: [{ run_number: 100 }],
        currentRunNumber: 100,
      }),
    ).toEqual({
      throttle: false,
      reason: "branch-not-eligible",
      n: null,
      rank: null,
    });
  });

  it("bypasses throttle on manual reruns (runAttempt > 1)", () => {
    expect(
      decideThrottle({
        rawConfig: '{"master": 3}',
        branch: "master",
        eventName: "push",
        runAttempt: 2,
        totalCount: 10,
        runs: [{ run_number: 100 }],
        currentRunNumber: 100,
      }),
    ).toEqual({ throttle: false, reason: "manual-rerun", n: null, rank: null });
  });

  it("fails open when config is unset or invalid", () => {
    expect(
      decideThrottle({
        rawConfig: "",
        branch: "master",
        eventName: "push",
        runAttempt: 1,
        totalCount: 10,
        runs: [{ run_number: 100 }],
        currentRunNumber: 100,
      }),
    ).toEqual({ throttle: false, reason: "disabled", n: null, rank: null });
  });

  it("runs exactly 1 in N pushes during a 3-commit burst on master", () => {
    const burstRuns = [
      { run_number: 5003 },
      { run_number: 5002 },
      { run_number: 5001 },
    ];
    const base = {
      rawConfig: '{"master": 3}',
      branch: "master",
      eventName: "push",
      runAttempt: 1,
      totalCount: 1003,
      runs: burstRuns,
    };

    expect(decideThrottle({ ...base, currentRunNumber: 5001 })).toEqual({
      throttle: true,
      reason: "throttled",
      n: 3,
      rank: 1001,
    });
    expect(decideThrottle({ ...base, currentRunNumber: 5002 })).toEqual({
      throttle: false,
      reason: "every-n-selected",
      n: 3,
      rank: 1002,
    });
    expect(decideThrottle({ ...base, currentRunNumber: 5003 })).toEqual({
      throttle: true,
      reason: "throttled",
      n: 3,
      rank: 1003,
    });
  });
});
