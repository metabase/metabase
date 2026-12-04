import { Octokit } from "@octokit/rest";

import {
  getLatestGreenCommit,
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

type Run = {
  id: number;
  run_attempt: number;
  event: string;
  head_branch: string;
  head_sha: string;
  status: string;
  conclusion: string | null;
};
const master: Run = {
  id: 42,
  run_attempt: 2,
  event: "push",
  head_branch: "master",
  head_sha: NEWER_1,
  status: "completed",
  conclusion: "success",
};

function releaseClient({
  marker = "skipped",
  runs = [master],
  testStep,
  greenChecks = 95,
  externalId = "42",
}: {
  marker?: string | null;
  runs?: Run[];
  testStep?: string;
  greenChecks?: number;
  externalId?: string | null;
} = {}) {
  const checks = Array.from({ length: greenChecks }, (_, i) => ({
    name: `check-${i}`,
    head_sha: NEWER_1,
    conclusion: "success",
    status: "completed",
  }));
  const github = new Octokit({
    request: {
      fetch: async (input: string | URL | Request) => {
        const url = new URL(
          typeof input === "string" || input instanceof URL ? input : input.url,
        );
        let body: unknown;
        if (url.pathname.endsWith("/check-runs")) {
          body = {
            total_count: checks.length + Number(marker !== null),
            check_runs:
              marker === null
                ? checks
                : [
                    ...checks,
                    {
                      name: "CI Throttled",
                      head_sha: NEWER_1,
                      external_id: externalId,
                      conclusion: marker,
                      status: "completed",
                    },
                  ],
          };
        } else if (url.pathname.includes("/compare/")) {
          body = { commits: [{ sha: NEWER_1 }] };
        } else if (url.pathname.endsWith("/jobs")) {
          expect(url.pathname).toContain("/runs/42/attempts/2/jobs");
          body = {
            total_count: 2,
            jobs: [
              {
                name: "driver-tests / gate / Detect changed files",
                steps: [
                  { name: "Test which files changed", conclusion: "success" },
                ],
              },
              {
                name: "frontend-tests / fe-tests-unit (1)",
                steps: [
                  { name: "Prepare environment", conclusion: "failure" },
                  {
                    name: "Run frontend unit tests",
                    conclusion:
                      testStep ??
                      (runs[0]?.conclusion === "success"
                        ? "success"
                        : "skipped"),
                  },
                ],
              },
            ],
          };
        } else if (
          url.pathname.endsWith("/actions/workflows/run-tests.yml/runs")
        ) {
          expect(url.searchParams.get("head_sha")).toBe(NEWER_1);
          expect(url.searchParams.get("event")).toBe("push");
          expect(url.searchParams.get("branch")).toBe("master");
          const matching = runs.filter(
            (r) =>
              r.event === "push" &&
              r.head_branch === "master" &&
              r.head_sha === NEWER_1,
          );
          body = { total_count: matching.length, workflow_runs: matching };
        } else {
          throw new Error(`Unexpected GitHub request: ${url}`);
        }
        return Response.json(body);
      },
    },
  });
  const args = { owner: "metabase", repo: "metabase", github };
  return {
    tag: () => isCommitThrottled({ ...args, ref: NEWER_1 }),
    green: () => getLatestGreenCommit({ ...args, branch: "release-x.61.x" }),
  };
}

describe("release eligibility for throttled commits", () => {
  it.each(["neutral", null])(
    "ignores the %s marker for ordinary green commits",
    async (marker) => {
      const client = releaseClient({ marker, runs: [] });
      expect((await client.tag()).throttled).toBe(false);
      expect(await client.green()).toBe(NEWER_1);
    },
  );

  it.each([
    { reason: "missing run", runs: [] },
    {
      reason: "attempt 1 failure",
      runs: [{ ...master, run_attempt: 1, conclusion: "failure" }],
    },
    {
      reason: "attempt 1 cancellation",
      runs: [{ ...master, run_attempt: 1, conclusion: "cancelled" }],
    },
    {
      reason: "in-progress retry",
      runs: [{ ...master, status: "in_progress", conclusion: null }],
    },
    {
      reason: "cancelled retry",
      runs: [{ ...master, conclusion: "cancelled" }],
    },
    {
      reason: "startup failure",
      runs: [{ ...master, conclusion: "startup_failure" }],
    },
    { reason: "failed setup", runs: [{ ...master, conclusion: "failure" }] },
    { reason: "PR retry", runs: [{ ...master, event: "pull_request" }] },
    {
      reason: "release branch retry",
      runs: [{ ...master, head_branch: "release-x.61.x" }],
    },
    {
      reason: "different master push at the same SHA",
      runs: [{ ...master, id: 41 }],
    },
  ])(
    "does not tag or automatically select a commit with $reason",
    async ({ runs }) => {
      const client = releaseClient({ runs });
      expect((await client.tag()).throttled).toBe(true);
      expect(await client.green()).toBeNull();
    },
  );

  it("does not treat a green retry with only skipped test steps as tested", async () => {
    const client = releaseClient({ testStep: "skipped" });
    expect((await client.tag()).throttled).toBe(true);
    expect(await client.green()).toBeNull();
  });

  it("allows the failed-test override, but not automatic green selection", async () => {
    const client = releaseClient({
      runs: [{ ...master, conclusion: "failure" }],
      testStep: "failure",
    });
    expect((await client.tag()).throttled).toBe(false);
    expect(await client.green()).toBeNull();
  });

  it("allows a successful master retry and still checks the other checks", async () => {
    const client = releaseClient();
    expect((await client.tag()).throttled).toBe(false);
    expect(await client.green()).toBe(NEWER_1);
    expect(await releaseClient({ greenChecks: 2 }).green()).toBeNull();
  });

  it("never guesses between two pushes for a legacy marker without a run ID", async () => {
    const client = releaseClient({
      externalId: null,
      runs: [master, { ...master, id: 43 }],
    });
    expect((await client.tag()).throttled).toBe(true);
    expect((await releaseClient({ externalId: null }).tag()).throttled).toBe(
      false,
    );
  });
});
