import console from "node:console";
import process from "node:process";

import { checkReleaseFiles } from "./bump-version.mjs";
import {
  git,
  packageVersion,
  releaseRange,
  stableVersion,
} from "./draft-changelog.mjs";

const repo = "metabase/metabase";
const origin = `https://github.com/${repo}.git`;
const workflow = ".github/workflows/ui-package-version-bump-pr.yml";
const requiredLabels = [".Team/DevEx", "ui-release-trigger"];
const taskIdPattern = /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$/;
const positiveInteger = /^[1-9][0-9]*$/;

/** @param {string} path */
async function github(path) {
  const response = await globalThis.fetch(
    `https://api.github.com/repos/${repo}/${path}`,
    {
      headers: {
        Accept: "application/vnd.github+json",
        "Cache-Control": "no-cache",
        "User-Agent": "metabase-ui-release-guard",
      },
      redirect: "error",
      signal: globalThis.AbortSignal.timeout(15000),
    },
  );
  if (!response.ok) {
    throw new Error(
      `Cannot verify release state from GitHub (HTTP ${response.status}).`,
    );
  }
  return {
    data: await response.json(),
    next: response.headers.get("link")?.includes('rel="next"') ?? false,
  };
}

/** @param {string} source @param {string} bump @param {string} run @param {string} attempt */
async function verifyRun(source, bump, run, attempt) {
  const base = `actions/runs/${run}`;
  const { data: original } = await github(base);
  const record =
    String(original?.run_attempt) === attempt
      ? original
      : (await github(`${base}/attempts/${attempt}`)).data;
  const created = Date.parse(original?.created_at);
  if (
    !Number.isFinite(created) ||
    String(original?.id) !== run ||
    String(record?.id) !== run ||
    String(record?.run_attempt) !== attempt ||
    record?.head_sha !== source ||
    record.head_branch !== "master" ||
    record.path !== workflow ||
    record.event !== "workflow_dispatch" ||
    record.display_title !== `UI Package Version Bump (${bump})` ||
    record.status !== "completed" ||
    record.conclusion !== "success" ||
    record.repository?.full_name !== repo ||
    record.head_repository?.full_name !== repo
  ) {
    throw new Error(
      "Cannot verify this successful manual run and attempt on the target master branch.",
    );
  }
  return created;
}

/** @param {string} ref */
function releaseRef(ref) {
  const owned = /^agent\/[^/]+\/ui-release-([1-9][0-9]*)-(.+)$/.exec(ref);
  const version = owned?.[2] ?? /^ui-package-version-bump-(.+)$/.exec(ref)?.[1];
  return version && stableVersion.test(version)
    ? { version, run: owned?.[1] }
    : null;
}

/** @param {"open" | "closed"} state @param {number} since */
async function* releasePulls(state, since) {
  for (let page = 1; ; page++) {
    const { data, next } = await github(
      `pulls?state=${state}&base=master&sort=created&direction=desc&per_page=100&page=${page}`,
    );
    if (!Array.isArray(data) || (next && data.length === 0)) {
      throw new Error("Cannot verify the GitHub pull request list.");
    }
    for (const pr of data) {
      const created = Date.parse(pr?.created_at);
      if (!Number.isFinite(created) || typeof pr?.head?.ref !== "string") {
        throw new Error("Cannot verify GitHub pull request metadata.");
      }
      if (state === "closed" && created < since) {
        return;
      }
      const release = releaseRef(pr.head.ref);
      if (!release || pr.head.repo === null) {
        continue;
      }
      if (
        typeof pr.head.repo?.full_name !== "string" ||
        typeof pr.base?.repo?.full_name !== "string" ||
        typeof pr.base.ref !== "string"
      ) {
        throw new Error(
          "Cannot verify the repository and base of a possible release pull request.",
        );
      }
      if (
        pr.head.repo.full_name !== repo ||
        pr.base.repo.full_name !== repo ||
        pr.base.ref !== "master"
      ) {
        continue;
      }
      if (
        !Number.isSafeInteger(pr.number) ||
        pr.number <= 0 ||
        typeof pr.draft !== "boolean" ||
        !Array.isArray(pr.labels) ||
        pr.labels.some((label) => typeof label?.name !== "string")
      ) {
        throw new Error("Cannot verify an existing UI release pull request.");
      }
      yield {
        ...release,
        url: `https://github.com/${repo}/pull/${pr.number}`,
        draft: pr.draft,
        labels: pr.labels.map(({ name }) => name),
      };
    }
    if (!next) {
      return;
    }
  }
}

/** @param {string} run @param {string} target @param {number} created */
async function existingRelease(run, target, created) {
  const open = [];
  for await (const pr of releasePulls("open", created)) {
    open.push(pr);
  }
  const original = open.find((pr) => pr.run === run);
  if (!original) {
    for await (const pr of releasePulls("closed", created)) {
      if (pr.run === run) {
        return {
          status: "closed",
          url: pr.url,
          next: "Check the original pull request outcome. If it closed unmerged, submit a new request.",
        };
      }
    }
  }
  const active = original ?? open[0];
  if (!active) {
    return null;
  }
  const missing = requiredLabels.filter(
    (label) => !active.labels.includes(label),
  );
  if (active.draft) {
    missing.push("Mark ready for review");
  }
  return {
    status: active.version === target ? "existing" : "conflict",
    url: active.url,
    version: active.version,
    missing,
    next: active.draft
      ? "Check the draft diff, add any missing labels and mark it ready. To abandon it, close the draft unmerged and submit a new request."
      : "Continue review in the existing pull request. Wait until it closes before requesting a different release.",
  };
}

/** @param {string} mode @param {string} source @param {string} bump @param {string} run @param {string} attempt @param {string} draft */
async function guard(mode, source, bump, run, attempt, draft) {
  const taskId = process.env.TASK_ID;
  if (!taskId || !taskIdPattern.test(taskId)) {
    throw new Error("Cannot verify the current platform task ID.");
  }
  if (
    !["entry", "push"].includes(mode) ||
    !positiveInteger.test(run ?? "") ||
    !positiveInteger.test(attempt ?? "")
  ) {
    throw new Error("Expected entry or push and a valid run ID and attempt.");
  }
  if (git("config", "--get", "remote.origin.url").trim() !== origin) {
    throw new Error("The clone origin is not the fixed release repository.");
  }
  const { version, target } = releaseRange(source, bump);
  const branch = `agent/${taskId}/ui-release-${run}-${target}`;
  if (mode === "entry") {
    if (
      git("status", "--porcelain") ||
      git("rev-parse", "HEAD").trim() !== source
    ) {
      throw new Error("Expected a clean checkout of the pinned source commit.");
    }
  } else {
    if (git("branch", "--show-current").trim() !== branch) {
      throw new Error(
        "Cannot push from outside the current task's release branch.",
      );
    }
    checkReleaseFiles("verify", source, bump, draft, repo);
  }
  const created = await verifyRun(source, bump, run, attempt);
  let remoteHead;
  try {
    remoteHead = git("ls-remote", "--symref", "origin", "HEAD");
  } catch {
    throw new Error("Cannot verify that the default branch is master.");
  }
  if (!remoteHead.split("\n").includes("ref: refs/heads/master\tHEAD")) {
    throw new Error("Cannot verify that the default branch is master.");
  }
  const existing = await existingRelease(run, target, created);
  if (existing) {
    return existing;
  }
  try {
    git("fetch", "--no-tags", "origin", "refs/heads/master");
  } catch {
    throw new Error("Cannot fetch the current master branch.");
  }
  const master = git("rev-parse", "FETCH_HEAD").trim();
  try {
    git("merge-base", "--is-ancestor", source, master);
  } catch {
    return {
      status: "blocked",
      reason: "The source commit is no longer on master.",
      next: "Submit a new request from master.",
    };
  }
  const currentVersion = packageVersion(master);
  if (currentVersion !== version) {
    return {
      status: "blocked",
      reason: `The package version on master is now ${currentVersion}. The request reviewed ${version}.`,
      next: "Submit a new request from master.",
    };
  }
  if (mode === "entry") {
    return { status: "proceed", branch };
  }
  if (
    git("ls-remote", "--heads", "origin", `refs/heads/agent/${taskId}/*`).trim()
  ) {
    throw new Error(
      "A branch already exists for this task. No branch was updated.",
    );
  }
  try {
    git(
      "-c",
      "push.followTags=false",
      "push",
      "origin",
      `HEAD:refs/heads/${branch}`,
    );
  } catch {
    throw new Error(
      "Could not confirm the release branch push. Check the task and branch before retrying.",
    );
  }
  return { status: "pushed", branch };
}

try {
  const result = await guard(...process.argv.slice(2));
  console.log(JSON.stringify(result));
  if (!["proceed", "pushed"].includes(result.status)) {
    process.exitCode = 1;
  }
} catch (err) {
  console.log(
    JSON.stringify({
      status: "blocked",
      reason:
        err instanceof Error
          ? err.message
          : "Cannot verify release preparation.",
      next: "Resolve the reported issue before retrying the original run.",
    }),
  );
  process.exitCode = 1;
}
