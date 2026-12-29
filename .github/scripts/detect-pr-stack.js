const DEFAULT_MAX_HOPS = 20;

function isMainBase(ref) {
  return ref === "master" || ref.startsWith("release-x.");
}

function isSameRepoPr(candidate, fullRepoName, excludeNumber) {
  return (
    candidate.number !== excludeNumber &&
    candidate.head?.repo?.full_name === fullRepoName
  );
}

async function findOpenParentPr({
  github,
  owner,
  repo,
  branchRef,
  excludeNumber,
}) {
  const fullRepoName = `${owner}/${repo}`;
  const { data } = await github.rest.pulls.list({
    owner,
    repo,
    state: "open",
    head: `${owner}:${branchRef}`,
    per_page: 10,
  });

  return (
    data.find((candidate) =>
      isSameRepoPr(candidate, fullRepoName, excludeNumber),
    ) ?? null
  );
}

/**
 * Classifies a pull request without GitHub's native `stack` metadata using the
 * open same-repo PR graph (`base.ref -> head.ref`).
 *
 * - Standalone PR targeting a non-main branch (no open parent PR): `defer`
 * - Middle PR (has open parent PR and an open same-author child PR): `stack-skip`
 * - Top PR (has open parent PR, no open same-author child PR): `defer`, plus
 *   `stackBaseRef` walked to the stack root so callers diff the full stack.
 */
async function detectPrStack({
  github,
  owner,
  repo,
  pr,
  maxHops = DEFAULT_MAX_HOPS,
}) {
  const fullRepoName = `${owner}/${repo}`;

  if (
    !pr.baseRef ||
    !pr.headRef ||
    pr.baseRef === pr.headRef ||
    isMainBase(pr.baseRef)
  ) {
    return { position: "bottom", verdict: "defer", stackBaseRef: null };
  }

  const parentPr = await findOpenParentPr({
    github,
    owner,
    repo,
    branchRef: pr.baseRef,
    excludeNumber: pr.number,
  });

  if (!parentPr) {
    return { position: "standalone", verdict: "defer", stackBaseRef: null };
  }

  if (pr.authorLogin) {
    const { data: children } = await github.rest.pulls.list({
      owner,
      repo,
      state: "open",
      base: pr.headRef,
      per_page: 100,
    });

    const hasSameAuthorChild = children.some(
      (candidate) =>
        isSameRepoPr(candidate, fullRepoName, pr.number) &&
        candidate.user?.login === pr.authorLogin,
    );

    if (hasSameAuthorChild) {
      return { position: "middle", verdict: "stack-skip", stackBaseRef: null };
    }
  }

  const visited = new Set([pr.headRef, pr.baseRef]);
  let currentRef = parentPr.base?.ref ?? null;
  let currentPrNumber = parentPr.number;

  for (let hop = 0; hop < maxHops && currentRef; hop++) {
    if (isMainBase(currentRef)) {
      return { position: "top", verdict: "defer", stackBaseRef: currentRef };
    }
    if (visited.has(currentRef)) {
      return { position: "top", verdict: "defer", stackBaseRef: null };
    }
    visited.add(currentRef);

    const nextParent = await findOpenParentPr({
      github,
      owner,
      repo,
      branchRef: currentRef,
      excludeNumber: currentPrNumber,
    });

    if (!nextParent) {
      return { position: "top", verdict: "defer", stackBaseRef: currentRef };
    }

    currentRef = nextParent.base?.ref ?? null;
    currentPrNumber = nextParent.number;
  }

  if (currentRef && isMainBase(currentRef)) {
    return { position: "top", verdict: "defer", stackBaseRef: currentRef };
  }

  return { position: "top", verdict: "defer", stackBaseRef: null };
}

module.exports = {
  detectPrStack,
};
