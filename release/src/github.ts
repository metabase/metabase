import type {
  GithubCheck,
  GithubProps,
  Issue,
  Milestone,
  ReleaseProps,
} from "./types";
import {
  getLastReleaseTag,
  getMilestoneName,
  getNextVersions,
  getOSSVersion,
} from "./version-helpers";

type MilestoneState = "open" | "closed" | "all";

export const getMilestones = async ({
  github,
  owner,
  repo,
  state = "all",
}: GithubProps & { state?: MilestoneState }) => {
  const milestones = await github.paginate(github.rest.issues.listMilestones, {
    owner,
    repo,
    state,
  });

  return milestones;
};

export const findMilestone = async ({
  version,
  github,
  owner,
  repo,
  state,
}: ReleaseProps & { state?: MilestoneState }) => {
  const milestones = await getMilestones({ github, owner, repo, state });
  const expectedMilestoneName = getMilestoneName(version);

  return milestones.find(
    (milestone: { title: string; number: number }) =>
      milestone.title === expectedMilestoneName,
  );
};

export const closeMilestone = async ({
  github,
  owner,
  repo,
  version,
}: ReleaseProps) => {
  const milestone = await findMilestone({ version, github, owner, repo });

  if (!milestone?.number) {
    console.log(`No milestone found for ${version}`);
    return;
  }

  await github.rest.issues.updateMilestone({
    owner,
    repo,
    milestone_number: milestone.number,
    state: "closed",
  });
};

export const openNextMilestones = async ({
  github,
  owner,
  repo,
  version,
}: ReleaseProps) => {
  const nextMilestones = getNextVersions(version).map((versionString) =>
    getMilestoneName(versionString),
  );

  await Promise.all(
    nextMilestones.map((milestoneName) =>
      github.rest.issues
        .createMilestone({
          owner,
          repo,
          title: milestoneName,
        })
        .catch(console.error),
    ),
  );
};

export const hasBeenReleased = async ({
  github,
  owner,
  repo,
  version,
}: ReleaseProps) => {
  // we only create a git tag for the open source version number as of Dec 2024
  const ossVersion = getOSSVersion(version);

  const previousRelease = await github.rest.git
    .getRef({
      owner,
      repo,
      ref: "tags/" + ossVersion,
    })
    .then(() => true)
    .catch(() => false);

  return previousRelease;
};

export const tagRelease = async ({
  github,
  version,
  commitHash,
  owner,
  repo,
}: ReleaseProps & { commitHash: string }) => {
  // we only create a git tag for the open source version number as of Dec 2024
  const ossVersion = getOSSVersion(version);

  const newRef = await github.rest.git.createRef({
    owner,
    repo,
    ref: `refs/tags/${ossVersion}`,
    sha: commitHash,
  });

  if (newRef.status !== 201) {
    throw new Error(`failed to tag release ${ossVersion}`);
  }
};

export type IssueSummary = Pick<
  Issue,
  "number" | "title" | "body" | "labels" | "pull_request"
> & {
  milestone?: Pick<Milestone, "number" | "title"> | null;
};

const _issueCache: Record<number, IssueSummary> = {};

const ISSUE_BATCH_SIZE = 50;

const ISSUE_FIELDS =
  "number title body url milestone { number title } labels(first: 100) { nodes { name } }";

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function buildIssuesQuery(issueNumbers: readonly number[]) {
  const fields = issueNumbers
    .map(
      (issueNumber) =>
        `i${issueNumber}: issueOrPullRequest(number: ${issueNumber}) { __typename ... on Issue { ${ISSUE_FIELDS} } ... on PullRequest { ${ISSUE_FIELDS} } }`,
    )
    .join("\n");

  return `query($owner: String!, $repo: String!) { repository(owner: $owner, name: $repo) { ${fields} } }`;
}

function toIssueSummary(node: unknown): IssueSummary | null {
  if (
    !isRecord(node) ||
    typeof node.number !== "number" ||
    typeof node.title !== "string"
  ) {
    return null;
  }

  const labelNodes =
    isRecord(node.labels) && Array.isArray(node.labels.nodes)
      ? node.labels.nodes
      : [];
  const milestone =
    isRecord(node.milestone) &&
    typeof node.milestone.number === "number" &&
    typeof node.milestone.title === "string"
      ? { number: node.milestone.number, title: node.milestone.title }
      : null;

  return {
    number: node.number,
    title: node.title,
    body: typeof node.body === "string" ? node.body : "",
    labels: labelNodes.filter(isRecord).map((label) => ({
      name: typeof label.name === "string" ? label.name : undefined,
    })),
    milestone,
    ...(node.__typename === "PullRequest" && typeof node.url === "string"
      ? { pull_request: { html_url: node.url } }
      : {}),
  };
}

type IssueBatchResult = {
  repository: unknown;
  failedAliases: ReadonlySet<string>;
};

function getFailedAliases(errors: unknown): Set<string> | null {
  if (!Array.isArray(errors)) {
    return null;
  }

  const failedAliases = new Set<string>();
  for (const error of errors) {
    const path = isRecord(error) ? error.path : undefined;
    if (
      !Array.isArray(path) ||
      path[0] !== "repository" ||
      typeof path[1] !== "string"
    ) {
      return null;
    }
    failedAliases.add(path[1]);
  }

  return failedAliases;
}

async function fetchIssueBatch({
  github,
  owner,
  repo,
  issueNumbers,
}: GithubProps & {
  issueNumbers: readonly number[];
}): Promise<IssueBatchResult> {
  try {
    const response: unknown = await github.graphql(
      buildIssuesQuery(issueNumbers),
      { owner, repo },
    );
    return {
      repository: isRecord(response) ? response.repository : undefined,
      failedAliases: new Set(),
    };
  } catch (err) {
    console.log(
      "GraphQL issue read failed:",
      err instanceof Error ? err.message : err,
    );
    const failedAliases = isRecord(err) ? getFailedAliases(err.errors) : null;
    if (!isRecord(err) || !isRecord(err.data) || !failedAliases) {
      return { repository: undefined, failedAliases: new Set() };
    }
    return { repository: err.data.repository, failedAliases };
  }
}

export async function prefetchIssues({
  github,
  owner,
  repo,
  issueNumbers,
}: GithubProps & { issueNumbers: readonly number[] }) {
  const uncachedNumbers = Array.from(
    new Set(issueNumbers.filter((issueNumber) => !_issueCache[issueNumber])),
  );

  for (
    let start = 0;
    start < uncachedNumbers.length;
    start += ISSUE_BATCH_SIZE
  ) {
    const batch = uncachedNumbers.slice(start, start + ISSUE_BATCH_SIZE);
    const { repository, failedAliases } = await fetchIssueBatch({
      github,
      owner,
      repo,
      issueNumbers: batch,
    });

    if (isRecord(repository)) {
      for (const issueNumber of batch) {
        const alias = `i${issueNumber}`;
        const issue = failedAliases.has(alias)
          ? null
          : toIssueSummary(repository[alias]);
        if (issue) {
          _issueCache[issueNumber] = issue;
        }
      }
    }

    console.log(
      `Read ${start + batch.length} of ${uncachedNumbers.length} issues with GraphQL`,
    );
  }
}

export async function getIssueWithCache({
  github,
  owner,
  repo,
  issueNumber,
}: GithubProps & { issueNumber: number }): Promise<IssueSummary | null> {
  if (_issueCache[issueNumber]) {
    return _issueCache[issueNumber];
  }

  const issue = await github.rest.issues
    .get({
      owner,
      repo,
      issue_number: issueNumber,
    })
    .catch((err: Error) => {
      console.log(err);
      return null;
    });

  if (issue?.data) {
    _issueCache[issueNumber] = issue.data as Issue;
  }

  return issue?.data as Issue | null;
}

function checksPassed(checks: GithubCheck[]) {
  // we need to check total checks to make sure we didn't hit a temporary state where all checks are passing
  // because only a few checks have triggered
  const MIN_TOTAL_CHECKS = 95; // v49 has 96 checks, v50 has 99 checks

  const failedChecks = checks.filter(
    (check) => !["success", "skipped"].includes(check.conclusion ?? ""),
  );

  const pendingChecks = checks.filter(
    (check) => check.status === "in_progress",
  );
  const totalChecks = checks.length;

  const sha = checks[0]?.head_sha;

  console.log({ sha, totalChecks, failedChecks, pendingChecks });

  return (
    failedChecks.length === 0 &&
    pendingChecks.length === 0 &&
    totalChecks >= MIN_TOTAL_CHECKS
  );
}

export async function getChecksForRef({
  github,
  owner,
  repo,
  ref,
}: GithubProps & { ref: string }) {
  const checks = await github.paginate(github.rest.checks.listForRef, {
    owner,
    repo,
    ref,
    per_page: 100,
  });

  return checks;
}

export async function getLatestGreenCommit({
  github,
  owner,
  repo,
  branch,
}: GithubProps & { branch: string }) {
  const MAX_COMMITS = 10;

  const compareResponse = await github.rest.repos.compareCommitsWithBasehead({
    owner,
    repo,
    basehead: `refs/heads/${branch}~${MAX_COMMITS}...refs/heads/${branch}`,
  });

  const commits = compareResponse.data.commits.reverse();

  for (const commit of commits) {
    const checks = await getChecksForRef({
      github,
      owner,
      repo,
      ref: commit.sha,
    });

    if (checksPassed(checks)) {
      return commit.sha;
    }
  }
  console.log("No green commit found");
  return null;
}

/**
 * True if `ref` is not strictly newer than the most recent release for this
 * major — i.e. its code is already shipped. We compare the last release tag
 * against the branch tip and check membership of `ref` in the returned commits
 * (which are exactly the commits on the branch that are NOT in the last
 * release's history). The previous SHA-equality check only caught the case
 * where `ref` was *the* last release tag's commit, and missed any older commit
 * further back in history — see DEV-2025.
 *
 * Known limitation: `compareCommitsWithBasehead` returns at most 250 commits
 * in a single page (the `commits` array is truncated even though `total_commits`
 * reflects the full count). If a release branch ever accumulates more than 250
 * commits since its last release tag, a candidate beyond the 250th would be
 * missing from `data.commits` and the gate would incorrectly say "already
 * released" → skip. Today's release cadence keeps `ahead_by` in single digits,
 * so this is theoretical, but worth knowing if cadence ever changes — the fix
 * is `github.paginate(github.rest.repos.compareCommitsWithBasehead, …)`.
 */
export async function hasCommitBeenReleased({
  github,
  owner,
  repo,
  ref,
  majorVersion,
}: GithubProps & { ref: string; majorVersion: number }) {
  const lastTag = await getLastReleaseTag({
    github,
    owner,
    repo,
    version: `v0.${majorVersion}.0`,
    ignorePatches: false,
    ignorePreReleases: false,
  });

  const tagDetail = await github.rest.git.getRef({
    owner,
    repo,
    ref: `tags/${lastTag}`,
  });

  const lastTagSha = tagDetail.data.object.sha;

  // Short-circuit when the candidate IS the last release tag's commit. The
  // compare API excludes the base from `data.commits`, so this case would
  // otherwise reach the membership check and return `true` only as a
  // side effect of "base is not in the commits list" — calling it out
  // explicitly is clearer and saves an API call.
  if (lastTagSha === ref) {
    return true;
  }

  const { data } = await github.rest.repos.compareCommitsWithBasehead({
    owner,
    repo,
    basehead: `${lastTagSha}...refs/heads/release-x.${majorVersion}.x`,
  });

  const isAheadOfLastRelease = data.commits.some((c) => c.sha === ref);

  console.log({ lastTag, lastTagSha, ref, isAheadOfLastRelease });

  return !isAheadOfLastRelease;
}

export async function getOpenBackportPrs({
  github,
  owner,
  repo,
  majorVersion,
}: GithubProps & { majorVersion: number }) {
  const backportBranch = `release-x.${majorVersion}.x`;
  // query PR's targeting backport branch
  const prs = await github.paginate(github.rest.pulls.list, {
    owner,
    repo,
    state: "open",
    base: backportBranch,
    per_page: 100,
  });

  return prs;
}
