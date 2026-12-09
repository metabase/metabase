const { findArtifact } = require("../actions/fetch-artifact/find-artifact.cjs");

const { requireRecoveryCI } = require("./release-uberjar.cjs");

const repo = { owner: "metabase", repo: "metabase" };
const sha = "a".repeat(40);
const branch = "release-x.58.x";
const green = {
  event: "push",
  head_sha: sha,
  head_branch: branch,
  status: "completed",
  conclusion: "success",
  html_url: "https://github.com/metabase/metabase/actions/runs/1",
  head_repository: { full_name: "metabase/metabase" },
};

it.each([
  ["absent", undefined],
  ["failed", { conclusion: "failure" }],
  ["pending", { status: "in_progress" }],
  ["throttled/cancelled", { conclusion: "cancelled" }],
  ["wrong SHA", { head_sha: "b".repeat(40) }],
  ["wrong branch", { head_branch: "master" }],
  ["PR", { event: "pull_request" }],
  ["fork", { head_repository: { full_name: "fork/metabase" } }],
])("refuses recovery for %s CI", async (_, change) => {
  const list = jest.fn().mockResolvedValue({
    data: { workflow_runs: change ? [{ ...green, ...change }, green] : [] },
  });
  await expect(requireRecoveryCI(list, repo, sha, branch)).rejects.toThrow(
    /Run tests/,
  );
});

it("accepts the latest successful release push attempt, including a full rerun", async () => {
  const list = jest.fn().mockResolvedValue({
    data: { workflow_runs: [{ ...green, run_attempt: 2 }] },
  });
  await requireRecoveryCI(list, repo, sha, branch);
  expect(list).toHaveBeenCalledWith({
    ...repo,
    workflow_id: "run-tests.yml",
    event: "push",
    head_sha: sha,
    branch,
    per_page: 1,
  });
});

it("does not build when CI history is unavailable", async () => {
  await expect(
    requireRecoveryCI(
      jest.fn().mockRejectedValue(Error("unavailable")),
      repo,
      sha,
      branch,
    ),
  ).rejects.toThrow("unavailable");
});

const name = "metabase-ee-abc-uberjar";
const live = { id: 7, name, expired: false };
const expired = { id: 8, name, expired: true };
const page = (artifacts, next = false) => ({
  data: { artifacts },
  headers: { link: next ? '<page>; rel="next"' : undefined },
});
const lookup = (list) =>
  findArtifact(
    { rest: { actions: { listArtifactsForRepo: list } } },
    repo,
    name,
  );

it.each([
  [[page([])], undefined],
  [[page([live], true)], live],
  [[page([expired])], expired],
  [[page([expired], true), page([{ ...live, name: "wrong" }, live])], live],
])(
  "selects the first live exact match or reports the expired match",
  async (pages, expected) => {
    const list = jest.fn(({ page: index }) => pages[index - 1]);
    await expect(lookup(list)).resolves.toEqual(expected);
    expect(list).toHaveBeenCalledTimes(pages.length);
    expect(list).toHaveBeenCalledWith(
      expect.objectContaining({ ...repo, name, page: 1 }),
    );
  },
);

it("propagates a GitHub 409 after an expired match", async () => {
  const error = Object.assign(Error("conflict"), { status: 409 });
  const list = jest
    .fn()
    .mockResolvedValueOnce(page([expired], true))
    .mockRejectedValueOnce(error);
  await expect(lookup(list)).rejects.toBe(error);
});
