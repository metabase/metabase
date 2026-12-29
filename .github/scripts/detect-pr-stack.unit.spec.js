const { detectPrStack } = require("./detect-pr-stack");

const OWNER = "metabase";
const REPO = "metabase";
const FULL_REPO = `${OWNER}/${REPO}`;

function makePr({
  number,
  head,
  base,
  author = "alice",
  headRepo = FULL_REPO,
}) {
  return {
    number,
    head: { ref: head, repo: headRepo ? { full_name: headRepo } : null },
    base: { ref: base },
    user: { login: author },
  };
}

function makeGithub(openPrs) {
  const list = jest.fn(async ({ state, head, base }) => {
    if (state !== "open") {
      return { data: [] };
    }
    let matches = openPrs;
    if (head) {
      const prefix = `${OWNER}:`;
      if (!head.startsWith(prefix)) {
        return { data: [] };
      }
      const ref = head.slice(prefix.length);
      matches = matches.filter(
        (pr) => pr.head.ref === ref && pr.head.repo?.full_name === FULL_REPO,
      );
    }
    if (base) {
      matches = matches.filter((pr) => pr.base.ref === base);
    }
    return { data: matches };
  });

  return { rest: { pulls: { list } }, list };
}

describe("detectPrStack", () => {
  it("returns bottom/defer without API calls when base is master or release-x.*", async () => {
    const github = makeGithub([]);

    await expect(
      detectPrStack({
        github,
        owner: OWNER,
        repo: REPO,
        pr: {
          number: 1,
          headRef: "stack-1",
          baseRef: "master",
          authorLogin: "alice",
        },
      }),
    ).resolves.toEqual({
      position: "bottom",
      verdict: "defer",
      stackBaseRef: null,
    });

    await expect(
      detectPrStack({
        github,
        owner: OWNER,
        repo: REPO,
        pr: {
          number: 2,
          headRef: "stack-1-bp",
          baseRef: "release-x.66.x",
          authorLogin: "alice",
        },
      }),
    ).resolves.toEqual({
      position: "bottom",
      verdict: "defer",
      stackBaseRef: null,
    });

    expect(github.list).not.toHaveBeenCalled();
  });

  it("returns standalone/defer when no open parent PR exists for a feature base branch", async () => {
    const openPrs = [
      makePr({ number: 10, head: "feat-step-1", base: "feat-integration" }),
      makePr({ number: 11, head: "feat-step-2", base: "feat-step-1" }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 10,
        headRef: "feat-step-1",
        baseRef: "feat-integration",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "standalone",
      verdict: "defer",
      stackBaseRef: null,
    });
  });

  it("returns middle/stack-skip when both an open parent PR and same-author child PR exist", async () => {
    const openPrs = [
      makePr({ number: 1, head: "stack-1", base: "master" }),
      makePr({ number: 2, head: "stack-2", base: "stack-1" }),
      makePr({ number: 3, head: "stack-3", base: "stack-2" }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 2,
        headRef: "stack-2",
        baseRef: "stack-1",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "middle",
      verdict: "stack-skip",
      stackBaseRef: null,
    });
  });

  it("does not treat non-release-x.* branches like release-notes as main bases", async () => {
    const openPrs = [
      makePr({ number: 1, head: "release-notes", base: "master" }),
      makePr({ number: 2, head: "notes-part-2", base: "release-notes" }),
      makePr({ number: 3, head: "notes-part-3", base: "notes-part-2" }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 2,
        headRef: "notes-part-2",
        baseRef: "release-notes",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "middle",
      verdict: "stack-skip",
      stackBaseRef: null,
    });
  });

  it("fails open to top/defer when authorLogin is missing even if a child PR exists", async () => {
    const openPrs = [
      makePr({ number: 1, head: "stack-1", base: "master", author: "alice" }),
      makePr({ number: 2, head: "stack-2", base: "stack-1", author: null }),
      makePr({ number: 3, head: "stack-3", base: "stack-2", author: null }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 2,
        headRef: "stack-2",
        baseRef: "stack-1",
        authorLogin: null,
      },
    });

    expect(result).toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: "master",
    });
    expect(github.list).toHaveBeenCalledTimes(1);
  });

  it("does not skip a PR whose only child PR is by another author or from a fork", async () => {
    const openPrs = [
      makePr({ number: 1, head: "stack-1", base: "master", author: "alice" }),
      makePr({ number: 2, head: "stack-2", base: "stack-1", author: "alice" }),
      makePr({
        number: 3,
        head: "bob-experiment",
        base: "stack-2",
        author: "bob",
      }),
      makePr({
        number: 4,
        head: "fork-experiment",
        base: "stack-2",
        author: "alice",
        headRepo: "alice/metabase",
      }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 2,
        headRef: "stack-2",
        baseRef: "stack-1",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: "master",
    });
  });

  it("walks up to master for the top PR of a multi-level stack", async () => {
    const openPrs = [
      makePr({ number: 1, head: "stack-1", base: "master" }),
      makePr({ number: 2, head: "stack-2", base: "stack-1" }),
      makePr({ number: 3, head: "stack-3", base: "stack-2" }),
      makePr({ number: 4, head: "stack-4", base: "stack-3" }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 4,
        headRef: "stack-4",
        baseRef: "stack-3",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: "master",
    });
  });

  it("walks up to the integration base branch when a stack is rooted on a non-main branch", async () => {
    const openPrs = [
      makePr({ number: 10, head: "emb-1", base: "custom-viz-main" }),
      makePr({ number: 11, head: "emb-2", base: "emb-1" }),
      makePr({ number: 12, head: "emb-3", base: "emb-2" }),
    ];
    const github = makeGithub(openPrs);

    const result = await detectPrStack({
      github,
      owner: OWNER,
      repo: REPO,
      pr: {
        number: 12,
        headRef: "emb-3",
        baseRef: "emb-2",
        authorLogin: "alice",
      },
    });

    expect(result).toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: "custom-viz-main",
    });
  });

  it("guards against cycles and max-hop overflow without throwing", async () => {
    const cyclicPrs = [
      makePr({ number: 1, head: "a", base: "b" }),
      makePr({ number: 2, head: "b", base: "a" }),
    ];
    const cyclicGithub = makeGithub(cyclicPrs);

    await expect(
      detectPrStack({
        github: cyclicGithub,
        owner: OWNER,
        repo: REPO,
        pr: { number: 3, headRef: "c", baseRef: "b", authorLogin: "alice" },
      }),
    ).resolves.toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: null,
    });
    expect(cyclicGithub.list).toHaveBeenCalledTimes(3);

    const deepPrs = [
      makePr({ number: 1, head: "s1", base: "master" }),
      makePr({ number: 2, head: "s2", base: "s1" }),
      makePr({ number: 3, head: "s3", base: "s2" }),
      makePr({ number: 4, head: "s4", base: "s3" }),
    ];
    const deepGithub = makeGithub(deepPrs);

    await expect(
      detectPrStack({
        github: deepGithub,
        owner: OWNER,
        repo: REPO,
        pr: { number: 4, headRef: "s4", baseRef: "s3", authorLogin: "alice" },
        maxHops: 1,
      }),
    ).resolves.toEqual({
      position: "top",
      verdict: "defer",
      stackBaseRef: null,
    });
  });
});
