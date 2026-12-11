import type { Octokit } from "@octokit/rest";

import { getNextMilestone, setMilestoneForCommits } from "./milestones";
import type { Milestone } from "./types";

type GraphqlNode = {
  __typename: "Issue" | "PullRequest";
  number: number;
  title: string;
  body: string;
  url: string;
  milestone: { number: number; title: string } | null;
  labels: { nodes: { name: string }[] };
};

const buildNode = ({
  number,
  isPullRequest = true,
  body = "",
  milestone = null,
}: {
  number: number;
  isPullRequest?: boolean;
  body?: string;
  milestone?: GraphqlNode["milestone"];
}): GraphqlNode => ({
  __typename: isPullRequest ? "PullRequest" : "Issue",
  number,
  title: `Item ${number}`,
  body,
  url: `https://github.com/metabase/metabase/pull/${number}`,
  milestone,
  labels: { nodes: [] },
});

const getRequestedNumbers = (query: string) =>
  Array.from(query.matchAll(/i(\d+): issueOrPullRequest/g), (match) =>
    Number(match[1]),
  );

const buildRepositoryResponse = (
  query: string,
  nodes: Record<number, GraphqlNode>,
) => ({
  repository: Object.fromEntries(
    getRequestedNumbers(query).map((number) => [
      `i${number}`,
      nodes[number] ?? null,
    ]),
  ),
});

describe("milestones", () => {
  const testMilestones = [
    { number: 577, title: "0.57.7" },
    { number: 578, title: "0.57.8" },
    { number: 580, title: "0.58" },
    { number: 581, title: "0.58.1" },
    { number: 599, title: "0.59.9" },
    { number: 5910, title: "0.59.10" },
    { number: 600, title: "0.60" },
    { number: 6010, title: "0.60.10" },
    { number: 6111, title: "0.61.1.1" },
    { number: 612, title: "0.61.2" },
    { number: 613, title: "0.61.3" },
    { number: 621, title: "0.62.1" },
    { number: 6220, title: "0.62.20" },
    { number: 62300, title: "0.62.300" },
    { number: 630, title: "0.63" },
  ] as Milestone[];

  describe("getNextMilestone", () => {
    it("can detect the next milestone for minor versions", () => {
      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 57,
        })?.number,
      ).toBe(577);

      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 59,
        })?.number,
      ).toBe(599);

      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 62,
        })?.number,
      ).toBe(621);
    });

    it("can detect the next milestone for major versions", () => {
      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 63,
        })?.number,
      ).toBe(630);
    });

    it("can detect the next milestone for mixed major and minor versions", () => {
      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 58,
        })?.number,
      ).toBe(580);

      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 60,
        })?.number,
      ).toBe(600);
    });

    it("should return undefined when milestone is missing", () => {
      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 56,
        })?.number,
      ).toBe(undefined);
    });

    it("should ignore patch versions", () => {
      expect(
        getNextMilestone({
          openMilestones: testMilestones,
          majorVersion: 61,
        })?.number,
      ).toBe(612);
    });
  });

  describe("setMilestoneForCommits", () => {
    const buildGithub = (nodes: Record<number, GraphqlNode> = {}) => ({
      paginate: jest.fn().mockResolvedValue(testMilestones),
      graphql: jest.fn((query: string) =>
        Promise.resolve(buildRepositoryResponse(query, nodes)),
      ),
      rest: {
        issues: {
          listMilestones: jest.fn(),
          get: jest.fn(),
          update: jest.fn().mockResolvedValue({}),
        },
      },
    });

    const asOctokit = (github: ReturnType<typeof buildGithub>) =>
      github as unknown as Octokit;

    const getUpdatedNumbers = (github: ReturnType<typeof buildGithub>) =>
      github.rest.issues.update.mock.calls.map(
        ([params]: [{ issue_number: number }]) => params.issue_number,
      );

    it("is a no-op when no commit messages reference a PR", async () => {
      const github = buildGithub();

      // e.g. the version-bump commit created when cutting a release branch
      await expect(
        setMilestoneForCommits({
          github: asOctokit(github),
          owner: "metabase",
          repo: "metabase",
          branchName: "release-x.57.x",
          commitMessages: ["Bump version to v0.57"],
        }),
      ).resolves.toBeUndefined();

      expect(github.rest.issues.update).not.toHaveBeenCalled();
    });

    it("reads PRs and linked issues with GraphQL and tags only items without a milestone", async () => {
      const github = buildGithub({
        101: buildNode({ number: 101, body: "Closes #201" }),
        102: buildNode({ number: 102 }),
        103: buildNode({
          number: 103,
          milestone: { number: 577, title: "0.57.7" },
        }),
        201: buildNode({ number: 201, isPullRequest: false }),
      });

      await setMilestoneForCommits({
        github: asOctokit(github),
        owner: "metabase",
        repo: "metabase",
        branchName: "release-x.57.x",
        commitMessages: [
          "Fix a thing (#101)",
          "Add a thing (#102)",
          "Change a thing (#103)",
        ],
        ignoreExistingMilestones: true,
      });

      expect(github.graphql).toHaveBeenCalledTimes(2);
      expect(getRequestedNumbers(github.graphql.mock.calls[0][0])).toEqual([
        101, 102, 103,
      ]);
      expect(getRequestedNumbers(github.graphql.mock.calls[1][0])).toEqual([
        201,
      ]);
      expect(github.rest.issues.get).not.toHaveBeenCalled();
      expect(getUpdatedNumbers(github)).toEqual([201, 102]);
      expect(github.rest.issues.update).toHaveBeenCalledWith(
        expect.objectContaining({ issue_number: 201, milestone: 577 }),
      );
    });

    it("reads at most 50 items in one GraphQL request", async () => {
      const prNumbers = Array.from({ length: 120 }, (_, index) => 1000 + index);
      const github = buildGithub(
        Object.fromEntries(
          prNumbers.map((number) => [
            number,
            buildNode({
              number,
              milestone: { number: 577, title: "0.57.7" },
            }),
          ]),
        ),
      );

      await setMilestoneForCommits({
        github: asOctokit(github),
        owner: "metabase",
        repo: "metabase",
        branchName: "release-x.57.x",
        commitMessages: prNumbers.map((number) => `Change (#${number})`),
        ignoreExistingMilestones: true,
      });

      expect(
        github.graphql.mock.calls.map(
          ([query]: [string]) => getRequestedNumbers(query).length,
        ),
      ).toEqual([50, 50, 20]);
      expect(github.rest.issues.get).not.toHaveBeenCalled();
      expect(github.rest.issues.update).not.toHaveBeenCalled();
    });

    it("reads an item with REST when GraphQL does not return it", async () => {
      const github = buildGithub();
      github.graphql.mockRejectedValueOnce(
        Object.assign(new Error("Could not resolve to an issue"), {
          data: {
            repository: { i301: buildNode({ number: 301 }), i302: null },
          },
          errors: [{ type: "NOT_FOUND", path: ["repository", "i302"] }],
        }),
      );
      github.rest.issues.get.mockResolvedValue({
        data: {
          number: 302,
          title: "Item 302",
          body: "",
          labels: [],
          milestone: null,
          pull_request: {
            html_url: "https://github.com/metabase/metabase/pull/302",
          },
        },
      });

      await setMilestoneForCommits({
        github: asOctokit(github),
        owner: "metabase",
        repo: "metabase",
        branchName: "release-x.57.x",
        commitMessages: ["Change (#301)", "Change (#302)"],
        ignoreExistingMilestones: true,
      });

      expect(github.rest.issues.get).toHaveBeenCalledTimes(1);
      expect(github.rest.issues.get).toHaveBeenCalledWith(
        expect.objectContaining({ issue_number: 302 }),
      );
      expect(getUpdatedNumbers(github)).toEqual([301, 302]);
    });

    it("reads an item with REST when one of its GraphQL fields fails", async () => {
      const github = buildGithub();
      github.graphql.mockRejectedValueOnce(
        Object.assign(new Error("Something went wrong"), {
          data: {
            repository: {
              i401: buildNode({ number: 401 }),
              i402: buildNode({ number: 402 }),
            },
          },
          errors: [{ path: ["repository", "i401", "milestone"] }],
        }),
      );
      github.rest.issues.get.mockResolvedValue({
        data: {
          number: 401,
          title: "Item 401",
          body: "",
          labels: [],
          milestone: { number: 600, title: "0.60" },
          pull_request: {
            html_url: "https://github.com/metabase/metabase/pull/401",
          },
        },
      });

      await setMilestoneForCommits({
        github: asOctokit(github),
        owner: "metabase",
        repo: "metabase",
        branchName: "release-x.57.x",
        commitMessages: ["Change (#401)", "Change (#402)"],
        ignoreExistingMilestones: true,
      });

      expect(github.rest.issues.get).toHaveBeenCalledTimes(1);
      expect(github.rest.issues.get).toHaveBeenCalledWith(
        expect.objectContaining({ issue_number: 401 }),
      );
      expect(getUpdatedNumbers(github)).toEqual([402]);
    });

    it("reads the whole batch with REST when a GraphQL error has no path", async () => {
      const github = buildGithub();
      github.graphql.mockRejectedValueOnce(
        Object.assign(new Error("Timeout"), {
          data: {
            repository: {
              i501: buildNode({ number: 501 }),
              i502: buildNode({ number: 502 }),
            },
          },
          errors: [{ message: "Timeout" }],
        }),
      );
      github.rest.issues.get.mockImplementation(
        ({ issue_number }: { issue_number: number }) =>
          Promise.resolve({
            data: {
              number: issue_number,
              title: `Item ${issue_number}`,
              body: "",
              labels: [],
              milestone: { number: 600, title: "0.60" },
              pull_request: {
                html_url: `https://github.com/metabase/metabase/pull/${issue_number}`,
              },
            },
          }),
      );

      await setMilestoneForCommits({
        github: asOctokit(github),
        owner: "metabase",
        repo: "metabase",
        branchName: "release-x.57.x",
        commitMessages: ["Change (#501)", "Change (#502)"],
        ignoreExistingMilestones: true,
      });

      expect(github.rest.issues.get).toHaveBeenCalledTimes(2);
      expect(github.rest.issues.update).not.toHaveBeenCalled();
    });
  });
});
