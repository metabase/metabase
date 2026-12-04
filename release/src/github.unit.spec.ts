import {
  CI_THROTTLED_CHECK_NAME,
  checksPassed,
  hasCommitBeenReleased,
  isCommitThrottled,
} from "./github";

// release-x.61.x window for these tests: lastTagSha is at index 0 (oldest),
// branch tip at the end. Commits NEWER than lastTagSha are those after it.
const LAST_TAG_SHA = "aaaa".repeat(10);
const PARENT_OF_LAST = "0000".repeat(10);
const NEWER_1 = "bbbb".repeat(10);
const NEWER_2 = "cccc".repeat(10);

const NEW_COMMITS_LIST = [{ sha: NEWER_1 }, { sha: NEWER_2 }];

describe("hasCommitBeenReleased", () => {
  const build = ({
    lastTag = "v0.61.2.7",
    commits = NEW_COMMITS_LIST,
  }: { lastTag?: string; commits?: Array<{ sha: string }> } = {}) => ({
    paginate: jest.fn().mockResolvedValue([{ ref: `refs/tags/${lastTag}` }]),
    rest: {
      git: {
        getRef: jest
          .fn()
          .mockResolvedValue({ data: { object: { sha: LAST_TAG_SHA } } }),
      },
      repos: {
        compareCommitsWithBasehead: jest
          .fn()
          .mockResolvedValue({ data: { commits } }),
      },
    },
  });

  const call = (github: ReturnType<typeof build>, ref: string) =>
    hasCommitBeenReleased({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref,
      majorVersion: 61,
    });

  it("returns false when the candidate is newer than the last release", async () => {
    await expect(call(build(), NEWER_2)).resolves.toBe(false);
  });

  // The DEV-2025 regression: the candidate is an ancestor of the last release
  // tag (e.g. green commit older than a manual/override release). It must be
  // treated as already released — the previous SHA-equality check missed this.
  it("returns true when the candidate is older than the last release", async () => {
    await expect(call(build(), PARENT_OF_LAST)).resolves.toBe(true);
  });

  it("short-circuits when the candidate IS the last release tag's commit", async () => {
    const github = build();
    await expect(call(github, LAST_TAG_SHA)).resolves.toBe(true);
    expect(github.rest.repos.compareCommitsWithBasehead).not.toHaveBeenCalled();
  });

  it("compares against the release branch tip for the given major", async () => {
    const github = build();
    await call(github, NEWER_1);

    expect(github.rest.repos.compareCommitsWithBasehead).toHaveBeenCalledWith(
      expect.objectContaining({
        basehead: `${LAST_TAG_SHA}...refs/heads/release-x.61.x`,
      }),
    );
  });
});

describe("checksPassed", () => {
  const makeCheck = (
    overrides: Partial<{
      name: string;
      status: string;
      conclusion: string | null;
      head_sha: string;
    }> = {},
  ) =>
    ({
      name: "be-tests",
      status: "completed",
      conclusion: "success",
      head_sha: NEWER_1,
      ...overrides,
    }) as any;

  it("accepts green checks with a neutral dry-run marker", () => {
    const checks = Array.from({ length: 95 }, (_, i) =>
      makeCheck({ name: `job-${i}` }),
    );
    expect(
      checksPassed([
        ...checks,
        makeCheck({ name: CI_THROTTLED_CHECK_NAME, conclusion: "neutral" }),
      ]),
    ).toBe(true);
  });

  it("rejects a throttled commit with fewer than 95 passing checks", () => {
    const checks = [
      makeCheck({ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }),
      makeCheck({ name: "lint", conclusion: "success" }),
      makeCheck({ name: "cljs", conclusion: "success" }),
    ];
    expect(checksPassed(checks)).toBe(false);
  });

  it("rejects a throttled commit even if 95+ skipped checks exist", () => {
    const checks = [
      makeCheck({ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }),
      ...Array.from({ length: 100 }, (_, i) =>
        makeCheck({ name: `job-${i}`, conclusion: "skipped" }),
      ),
    ];
    expect(checksPassed(checks)).toBe(false);
  });

  it("accepts a previously throttled commit after manual rerun passes 95+ checks", () => {
    const checks = [
      makeCheck({ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }),
      ...Array.from({ length: 96 }, (_, i) =>
        makeCheck({ name: `job-${i}`, conclusion: "success" }),
      ),
    ];
    expect(checksPassed(checks)).toBe(true);
  });
});

describe("isCommitThrottled", () => {
  const build = ({
    checks = [],
    runs = [],
  }: {
    checks?: Array<{
      name: string;
      conclusion: string | null;
      status?: string;
    }>;
    runs?: Array<{
      name: string;
      run_attempt: number;
      status: string;
      conclusion: string | null;
    }>;
  }) => ({
    paginate: jest.fn().mockResolvedValue(checks),
    rest: {
      checks: { listForRef: jest.fn() },
      actions: {
        listWorkflowRunsForRepo: jest
          .fn()
          .mockResolvedValue({ data: { workflow_runs: runs } }),
      },
    },
  });

  it.each(["cancelled", "failure"])(
    "keeps a throttled commit blocked when attempt 1 ends in %s",
    async (conclusion) => {
      const github = build({
        checks: [{ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }],
        runs: [
          {
            name: "Run tests",
            run_attempt: 1,
            status: "completed",
            conclusion,
          },
        ],
      });
      const result = await isCommitThrottled({
        github: github as any,
        owner: "metabase",
        repo: "metabase",
        ref: NEWER_1,
      });
      expect(result.throttled).toBe(true);
    },
  );

  it("returns throttled=false when no Run tests workflow run exists and no CI Throttled check is present (e.g. expired runs)", async () => {
    const github = build({ checks: [], runs: [] });
    const result = await isCommitThrottled({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref: NEWER_1,
    });
    expect(result.throttled).toBe(false);
  });

  it("returns throttled=true when CI Throttled check is present and no Run tests run exists", async () => {
    const github = build({
      checks: [{ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }],
      runs: [],
    });
    const result = await isCommitThrottled({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref: NEWER_1,
    });
    expect(result.throttled).toBe(true);
  });

  it("returns throttled=true when a manual rerun (attempt 2) is still in progress", async () => {
    const github = build({
      checks: [{ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }],
      runs: [
        {
          name: "Run tests",
          run_attempt: 2,
          status: "in_progress",
          conclusion: null,
        },
      ],
    });
    const result = await isCommitThrottled({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref: NEWER_1,
    });
    expect(result.throttled).toBe(true);
  });

  it("returns throttled=true when a manual rerun (attempt 2) was cancelled", async () => {
    const github = build({
      checks: [{ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }],
      runs: [
        {
          name: "Run tests",
          run_attempt: 2,
          status: "completed",
          conclusion: "cancelled",
        },
      ],
    });
    const result = await isCommitThrottled({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref: NEWER_1,
    });
    expect(result.throttled).toBe(true);
  });

  it("returns throttled=false after a manual rerun completes (even with a flaky failure)", async () => {
    const github = build({
      checks: [{ name: CI_THROTTLED_CHECK_NAME, conclusion: "skipped" }],
      runs: [
        {
          name: "Run tests",
          run_attempt: 2,
          status: "completed",
          conclusion: "failure",
        },
      ],
    });
    const result = await isCommitThrottled({
      github: github as any,
      owner: "metabase",
      repo: "metabase",
      ref: NEWER_1,
    });
    expect(result.throttled).toBe(false);
  });
});
