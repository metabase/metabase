const {
  CI_THROTTLED_CHECK_NAME,
  DEFAULT_THROTTLE_N,
  applyMasterThrottle,
  crossedMultiple,
  decideThrottle,
  parseThrottleN,
} = require("./ci-throttle");

describe("parseThrottleN", () => {
  it("parses a valid integer N >= 2 for master in JSON map", () => {
    expect(parseThrottleN('{"master": 3}', "master")).toBe(3);
    expect(parseThrottleN('{"master": 2}', "master")).toBe(2);
  });

  it("supports plain integer and default-3 shorthands for master", () => {
    expect(DEFAULT_THROTTLE_N).toBe(3);
    expect(parseThrottleN("3", "master")).toBe(3);
    expect(parseThrottleN("5", "master")).toBe(5);
    expect(parseThrottleN("true", "master")).toBe(3);
    expect(parseThrottleN("{}", "master")).toBe(3);
  });

  it("returns null for empty, unset, false, or invalid config", () => {
    expect(parseThrottleN(undefined, "master")).toBeNull();
    expect(parseThrottleN("", "master")).toBeNull();
    expect(parseThrottleN("   ", "master")).toBeNull();
    expect(parseThrottleN("false", "master")).toBeNull();
    expect(parseThrottleN("not-json", "master")).toBeNull();
    expect(parseThrottleN("[]", "master")).toBeNull();
  });

  it("returns null for non-integer or N <= 1 values", () => {
    expect(parseThrottleN('{"master": 1}', "master")).toBeNull();
    expect(parseThrottleN('{"master": 0}', "master")).toBeNull();
    expect(parseThrottleN('{"master": -2}', "master")).toBeNull();
    expect(parseThrottleN('{"master": 2.5}', "master")).toBeNull();
    expect(parseThrottleN('{"master": "3"}', "master")).toBeNull();
    expect(parseThrottleN("1", "master")).toBeNull();
  });

  it("enforces master-only throttling even if a release branch is configured", () => {
    expect(
      parseThrottleN('{"release-x.54.x": 3}', "release-x.54.x"),
    ).toBeNull();
    expect(parseThrottleN('{"master": 3}', "release-x.54.x")).toBeNull();
    expect(parseThrottleN("3", "release-x.54.x")).toBeNull();
  });
});

describe("applyMasterThrottle", () => {
  const simulate = (dryRun, breakAt) => {
    const fail = () => {
      throw new Error(breakAt);
    };
    const github = {
      graphql:
        breakAt === "lookup"
          ? fail
          : async () => ({
              repository: {
                head: { history: { totalCount: 101 } },
                before: { history: { totalCount: 100 } },
              },
            }),
      rest: {
        checks: {
          create: jest.fn(breakAt === "marker" ? fail : async () => {}),
        },
        actions: { cancelWorkflowRun: jest.fn(fail) },
      },
    };
    const core = { warning: jest.fn(), info: jest.fn(), setOutput: jest.fn() };
    const result = applyMasterThrottle({
      github,
      core,
      context: {
        repo: { owner: "o", repo: "r" },
        sha: "abc",
        runId: 42,
        eventName: "push",
      },
      env: {
        CI_THROTTLE_CONFIG: "3",
        CI_THROTTLE_DRY_RUN: String(dryRun),
        BEFORE_SHA: "def",
        REF_NAME: "master",
        RUN_ATTEMPT: "1",
      },
    });
    return { result, github, core };
  };
  it.each(["lookup", "marker"])(
    "keeps normal CI on a dry-run %s error",
    async (kind) => {
      const { result, github, core } = simulate(true, kind);
      await result;
      expect(core.warning).toHaveBeenCalled();
      expect(core.setOutput).not.toHaveBeenCalledWith(
        "verdict",
        "throttle-skip",
      );
      expect(github.rest.actions.cancelWorkflowRun).not.toHaveBeenCalled();
    },
  );
  it("records the run ID and does not swallow a live cancellation error", async () => {
    const { result, github } = simulate(false, "cancel");
    await expect(result).rejects.toThrow("cancel");
    expect(github.rest.checks.create).toHaveBeenCalledWith(
      expect.objectContaining({ external_id: "42", conclusion: "skipped" }),
    );
  });
});

describe("crossedMultiple", () => {
  it("returns true only when pushing from beforeCount to headCount crosses a multiple of N", () => {
    expect(crossedMultiple(99, 100, 3)).toBe(false);
    expect(crossedMultiple(100, 101, 3)).toBe(false);
    expect(crossedMultiple(101, 102, 3)).toBe(true);
    expect(crossedMultiple(102, 103, 3)).toBe(false);
  });

  it("returns true for a multi-commit push that crosses a multiple of N", () => {
    expect(crossedMultiple(100, 103, 3)).toBe(true);
    expect(crossedMultiple(100, 106, 3)).toBe(true);
  });

  it("falls back to headCount % N === 0 when beforeCount is unavailable or >= headCount", () => {
    expect(crossedMultiple(null, 102, 3)).toBe(true);
    expect(crossedMultiple(null, 101, 3)).toBe(false);
    expect(crossedMultiple(105, 102, 3)).toBe(true);
    expect(crossedMultiple(105, 101, 3)).toBe(false);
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
        beforeCount: 100,
        headCount: 101,
      }),
    ).toEqual({
      throttle: false,
      reason: "not-push",
      n: null,
      headCount: null,
    });
  });

  it("does not throttle release branches", () => {
    expect(
      decideThrottle({
        rawConfig: '{"master": 3, "release-x.54.x": 3}',
        branch: "release-x.54.x",
        eventName: "push",
        runAttempt: 1,
        beforeCount: 100,
        headCount: 101,
      }),
    ).toEqual({
      throttle: false,
      reason: "branch-not-eligible",
      n: null,
      headCount: null,
    });
  });

  it("bypasses throttle on manual reruns (runAttempt > 1)", () => {
    expect(
      decideThrottle({
        rawConfig: '{"master": 3}',
        branch: "master",
        eventName: "push",
        runAttempt: 2,
        beforeCount: 100,
        headCount: 101,
      }),
    ).toEqual({
      throttle: false,
      reason: "manual-rerun",
      n: null,
      headCount: null,
    });
  });

  it("fails open when config is unset/invalid or headCount is missing", () => {
    expect(
      decideThrottle({
        rawConfig: "",
        branch: "master",
        eventName: "push",
        runAttempt: 1,
        beforeCount: 100,
        headCount: 101,
      }),
    ).toEqual({
      throttle: false,
      reason: "disabled",
      n: null,
      headCount: null,
    });

    expect(
      decideThrottle({
        rawConfig: '{"master": 3}',
        branch: "master",
        eventName: "push",
        runAttempt: 1,
        beforeCount: null,
        headCount: null,
      }),
    ).toEqual({
      throttle: false,
      reason: "missing-commit-count",
      n: 3,
      headCount: null,
    });
  });

  it("runs exactly 1 in N pushes deterministically from commit history count", () => {
    const base = {
      rawConfig: '{"master": 3}',
      branch: "master",
      eventName: "push",
      runAttempt: 1,
    };

    expect(
      decideThrottle({ ...base, beforeCount: 99, headCount: 100 }),
    ).toEqual({
      throttle: true,
      reason: "throttled",
      n: 3,
      headCount: 100,
    });
    expect(
      decideThrottle({ ...base, beforeCount: 100, headCount: 101 }),
    ).toEqual({
      throttle: true,
      reason: "throttled",
      n: 3,
      headCount: 101,
    });
    expect(
      decideThrottle({ ...base, beforeCount: 101, headCount: 102 }),
    ).toEqual({
      throttle: false,
      reason: "every-n-selected",
      n: 3,
      headCount: 102,
    });
  });
});
