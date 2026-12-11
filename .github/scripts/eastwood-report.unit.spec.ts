import {
  type Attribution,
  type Finding,
  type GitHubAuthor,
  MAX_BISECTS,
  MAX_LISTED,
  MAX_MSG,
  applyBisected,
  bisectTargets,
  cacheAuthors,
  carryOver,
  formatReport,
  matchAttribution,
  matchAuthor,
  namespaceOf,
  parseWarnings,
  reportsByTarget,
} from "./eastwood-report";

const finding = (overrides: Partial<Finding> = {}): Finding => ({
  target: "tests",
  file: "test/metabase/foo_test.clj",
  line: 12,
  column: 3,
  linter: "suspicious-test",
  msg: "Found (is ...) form",
  key: "test/metabase/foo_test.clj: suspicious-test: Found (is ...) form",
  namespace: "metabase.foo-test",
  firstSeen: "2026-11-02",
  ...overrides,
});

const context = {
  target: "tests" as const,
  date: "2026-11-02",
  runUrl: "https://github.com/metabase/metabase/actions/runs/1",
  repoUrl: "https://github.com/metabase/metabase",
  headSha: "h".repeat(40),
  baseSha: "b".repeat(40),
  authors: new Map<string, Attribution>(),
};

const headings = (report: string) =>
  report.split("\n").filter((line) => line.startsWith("#"));

describe("namespaceOf", () => {
  it.each([
    ["src/metabase/util/match.clj", "metabase.util.match"],
    ["test/metabase/api/macros_test.clj", "metabase.api.macros-test"],
    [
      "enterprise/backend/test/metabase_enterprise/foo_test.clj",
      "metabase-enterprise.foo-test",
    ],
    [
      "modules/drivers/snowflake/src/metabase/driver/snowflake.clj",
      "metabase.driver.snowflake",
    ],
    ["dev/src/dev.clj", "dev"],
    ["src/metabase/lib/core.cljc", "metabase.lib.core"],
  ])("reads %s as %s", (file, namespace) => {
    expect(namespaceOf(file)).toBe(namespace);
  });

  it("knows no namespace outside the source roots", () => {
    expect(namespaceOf("jar:file:/x.jar!/clojure/core.clj")).toBeUndefined();
  });
});

describe("parseWarnings", () => {
  it("reads each warning, keyed without its position, and joins continuation lines to the message", () => {
    const text = [
      "Entering directory `/home/runner/work/metabase/metabase'",
      "test/metabase/foo_test.clj:12:3: suspicious-test: Found (is ...) form",
      "src/metabase/bar.clj:7:1: unused-ret-vals {:kind :pure}: Pure value discarded",
      "src/metabase/bar.clj:9:5: deprecations: Instance method 'public x' is deprecated.",
      "  second line",
      "",
    ].join("\n");
    expect(parseWarnings("source", text)).toEqual([
      expect.objectContaining({
        file: "test/metabase/foo_test.clj",
        line: 12,
        column: 3,
        linter: "suspicious-test",
        key: "test/metabase/foo_test.clj: suspicious-test: Found (is ...) form",
        namespace: "metabase.foo-test",
      }),
      expect.objectContaining({
        linter: "unused-ret-vals",
        line: 7,
        key: "src/metabase/bar.clj: unused-ret-vals {:kind :pure}: Pure value discarded",
      }),
      expect.objectContaining({
        linter: "deprecations",
        msg: "Instance method 'public x' is deprecated.\n  second line",
      }),
    ]);
  });
});

describe("carryOver", () => {
  const cause = { sha: "a".repeat(40), subject: "Old change (#85000)" };
  const earlier = finding({ cause, firstSeen: "2026-10-19", line: 10 });

  it("keeps a finding's cause and first-seen date from the previous run, even when its line moved", () => {
    expect(carryOver([finding({ line: 14 })], [earlier], "2026-11-02")).toEqual(
      [finding({ line: 14, cause, firstSeen: "2026-10-19", carried: true })],
    );
  });

  it("dates a finding the previous run didn't report today, and leaves its cause to blame", () => {
    const fresh = finding({ key: "other", firstSeen: undefined });
    expect(carryOver([fresh], [earlier], "2026-11-02")).toEqual([
      { ...fresh, firstSeen: "2026-11-02" },
    ]);
  });

  it("matches each previous finding once, so a second copy of a warning is new", () => {
    const findings = carryOver(
      [finding(), finding({ line: 30 })],
      [earlier],
      "2026-11-02",
    );
    expect(findings.map((f) => f.carried)).toEqual([true, undefined]);
  });

  it("doesn't match the same warning from the other target", () => {
    expect(
      carryOver([finding({ target: "source" })], [earlier], "2026-11-02")[0]
        .carried,
    ).toBeUndefined();
  });
});

describe("bisectTargets", () => {
  it("lists each new namespace and linter blame left without a cause, once", () => {
    expect(
      bisectTargets([
        finding(),
        finding({ line: 20 }),
        finding({ linter: "constant-test" }),
        finding({
          namespace: "metabase.bar-test",
          cause: { sha: "a", subject: "x" },
        }),
        finding({ namespace: "metabase.baz-test", carried: true }),
        finding({ namespace: undefined }),
      ]),
    ).toEqual([
      "tests metabase.foo-test suspicious-test",
      "tests metabase.foo-test constant-test",
    ]);
  });

  it(`stops at ${MAX_BISECTS}`, () => {
    const many = Array.from({ length: MAX_BISECTS + 2 }, (_, i) =>
      finding({ namespace: `metabase.ns-${i}` }),
    );
    expect(bisectTargets(many)).toHaveLength(MAX_BISECTS);
  });
});

describe("applyBisected", () => {
  it("fills in the bisected commit only for new findings without a cause", () => {
    const blamed = finding({ cause: { sha: "b", subject: "Blamed" } });
    const carried = finding({ carried: true });
    const result = applyBisected(
      [finding(), blamed, carried, finding({ linter: "constant-test" })],
      "tests metabase.foo-test suspicious-test c0ffee\n",
      (sha) => `Subject of ${sha}`,
    );
    expect(result.map((f) => f.cause)).toEqual([
      { sha: "c0ffee", subject: "Subject of c0ffee" },
      { sha: "b", subject: "Blamed" },
      undefined,
      undefined,
    ]);
  });
});

describe("formatReport", () => {
  const one = { sha: "1".repeat(40), subject: "Fix things (#85001)" };
  const two = { sha: "2".repeat(40), subject: "Direct commit" };

  it("puts new findings before those still open, each grouped under its cause", () => {
    const report = formatReport(
      [
        finding({ cause: one }),
        finding({ line: 30 }),
        finding({ cause: two, line: 40 }),
        finding({ cause: two, line: 50 }),
        finding({
          cause: one,
          line: 60,
          carried: true,
          firstSeen: "2026-10-26",
        }),
        finding({
          cause: one,
          line: 70,
          carried: true,
          firstSeen: "2026-10-19",
        }),
      ],
      context,
    );
    expect(headings(report)).toEqual([
      "## New since the previous run",
      "### [`22222222222`](https://github.com/metabase/metabase/commit/2222222222222222222222222222222222222222) Direct commit",
      "### [#85001](https://github.com/metabase/metabase/pull/85001) Fix things",
      "### Cause not found",
      "## Still open",
      "### [#85001](https://github.com/metabase/metabase/pull/85001) Fix things, first seen 2026-10-19",
    ]);
    expect(report).toContain(
      "found **6 findings** in the tests on 2026-11-02 ([run](https://github.com/metabase/metabase/actions/runs/1)): 4 new since the previous run at [`bbbbbbbbbbb`]",
    );
    expect(report).toContain(
      "- [`test/metabase/foo_test.clj:12`](https://github.com/metabase/metabase/blob/hhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhh/test/metabase/foo_test.clj#L12) `suspicious-test`: Found (is ...) form",
    );
  });

  it(`lists at most ${MAX_LISTED} findings and counts the rest`, () => {
    const many = Array.from({ length: MAX_LISTED + 5 }, (_, i) =>
      finding({ line: i + 1 }),
    );
    const report = formatReport(many, context);
    expect(
      report.split("\n").filter((line) => line.startsWith("- ")),
    ).toHaveLength(MAX_LISTED);
    expect(report).toContain("…and 5 more in the run.");
  });

  it(`counts only findings toward the ${MAX_LISTED} it lists`, () => {
    const many = Array.from({ length: MAX_LISTED }, (_, i) =>
      finding({ line: i + 1, cause: one }),
    );
    const report = formatReport(many, {
      ...context,
      authors: new Map([[one.sha, { author: { login: "ada" } }]]),
    });
    expect(
      report.split("\n").filter((line) => line.startsWith("- ")),
    ).toHaveLength(MAX_LISTED);
    expect(report).not.toContain("more in the run");
  });

  it(`cuts a message at ${MAX_MSG} characters, and puts it on one line`, () => {
    const report = formatReport(
      [finding({ msg: `first\nsecond ${"x".repeat(MAX_MSG)}` })],
      context,
    );
    const item = report.split("\n").find((line) => line.startsWith("- "));
    expect(item).toMatch(/`suspicious-test`: first second x+…$/);
    expect(item?.split("`: ")[1]).toHaveLength(MAX_MSG + 1);
  });

  it("leaves out a section with nothing in it", () => {
    expect(
      headings(formatReport([finding({ carried: true })], context)),
    ).toEqual(["## Still open", "### Cause not found, first seen 2026-11-02"]);
  });

  it("lists everything together, under the last change to each line, when there is no previous run", () => {
    const report = formatReport([finding({ cause: one })], {
      ...context,
      baseSha: "",
    });
    expect(headings(report)).toEqual([
      "## Findings",
      "### [#85001](https://github.com/metabase/metabase/pull/85001) Fix things",
    ]);
    expect(report).toContain("No earlier run left a report to compare with");
  });

  it("names each cause's author under it, as a Linear mention when there is one", () => {
    const report = formatReport(
      [finding({ cause: one }), finding({ cause: two, line: 40 })],
      {
        ...context,
        authors: new Map([
          [
            one.sha,
            {
              author: { linearUrl: "https://linear.app/metabase/profiles/ada" },
            },
          ],
          [two.sha, { author: { login: "bob" } }],
        ]),
      },
    );
    expect(report).toContain(
      "Fix things\n\nAuthor: https://linear.app/metabase/profiles/ada\n\n- ",
    );
    expect(report).toContain(
      "Direct commit\n\nAuthor: [bob](https://github.com/bob) on GitHub\n\n- ",
    );
  });

  it("mentions nobody under a still-open finding, since the mention went out when it was new", () => {
    const report = formatReport(
      [
        finding({ cause: one, carried: true }),
        finding({ cause: two, carried: true, line: 40 }),
      ],
      {
        ...context,
        authors: new Map([
          [
            one.sha,
            {
              author: {
                linearUrl: "https://linear.app/metabase/profiles/ada",
                login: "ada",
              },
            },
          ],
          [
            two.sha,
            {
              author: { linearUrl: "https://linear.app/metabase/profiles/bob" },
            },
          ],
        ]),
      },
    );
    expect(report).not.toContain("linear.app");
    expect(report).toContain(
      "first seen 2026-11-02\n\nAuthor: [ada](https://github.com/ada) on GitHub\n\n- ",
    );
    expect(report.match(/Author:/g)).toHaveLength(1);
  });
});

describe("reportsByTarget", () => {
  const { target: _target, ...rest } = context;

  it("reports each target's own findings, and nothing for a target without any", () => {
    const reports = reportsByTarget(
      [
        finding({ file: "test/metabase/a_test.clj" }),
        finding({ file: "test/metabase/b_test.clj" }),
      ],
      rest,
    );
    expect(reports.source).toBe("");
    expect(reports.tests).toContain("found **2 findings** in the tests");
  });

  it("keeps the targets apart when both have findings", () => {
    const reports = reportsByTarget(
      [finding(), finding({ target: "source", file: "src/metabase/a.clj" })],
      rest,
    );
    expect(reports.source).toContain("found **1 findings** in the source code");
    expect(reports.source).toContain("src/metabase/a.clj");
    expect(reports.source).not.toContain("test/metabase/foo_test.clj");
    expect(reports.tests).toContain("found **1 findings** in the tests");
    expect(reports.tests).not.toContain("src/metabase/a.clj");
  });
});

describe("matchAuthor", () => {
  const ada = {
    gitHubUserId: "42",
    email: "ada@metabase.com",
    url: "https://linear.app/metabase/profiles/ada",
  };
  const bob = {
    gitHubUserId: null,
    email: "bob@metabase.com",
    url: "https://linear.app/metabase/profiles/bob",
  };
  const user = { login: "someone", id: 7, type: "User" };
  const email = "x@example.com";

  it("mentions the Linear account linked to the GitHub user", () => {
    expect(
      matchAuthor({ user: { ...user, id: 42 }, email }, [bob, ada]),
    ).toEqual({
      linearUrl: ada.url,
      login: "someone",
    });
  });

  it("falls back to the commit's email, ignoring case", () => {
    expect(
      matchAuthor({ user, email: "Bob@Metabase.com" }, [ada, bob]),
    ).toEqual({
      linearUrl: bob.url,
      login: "someone",
    });
  });

  it("matches the email of a commit GitHub has no account for", () => {
    expect(matchAuthor({ email: "bob@metabase.com" }, [ada, bob])).toEqual({
      linearUrl: bob.url,
    });
  });

  it("names the GitHub login when no Linear account matches", () => {
    expect(matchAuthor({ user, email }, [ada, bob])).toEqual({
      login: "someone",
    });
  });

  it("names nobody for a bot, or for a commit no account matches", () => {
    expect(
      matchAuthor({ user: { ...user, id: 42, type: "Bot" }, email }, [ada]),
    ).toBeUndefined();
    expect(matchAuthor({ email }, [ada, bob])).toBeUndefined();
  });
});

describe("merger attribution", () => {
  const author = { login: "contributor", id: 7, type: "User" };
  const merger = { login: "maintainer", id: 42, type: "User" };
  const linearUser = {
    gitHubUserId: "42",
    email: "maintainer@metabase.com",
    url: "https://linear.app/metabase/profiles/maintainer",
  };
  const identity: GitHubAuthor = {
    user: author,
    email: "contributor@example.com",
    merger,
  };

  it("mentions the merger while retaining the external author's attribution", () => {
    const attribution = matchAttribution(identity, [linearUser]);
    expect(attribution).toEqual({
      author: { login: "contributor" },
      merger: { login: "maintainer", linearUrl: linearUser.url },
    });
    const report = formatReport(
      [finding({ cause: { sha: "a".repeat(40), subject: "Fix (#123)" } })],
      {
        ...context,
        authors: new Map([["a".repeat(40), attribution]]),
      },
    );
    expect(report).toContain(
      "Author: [contributor](https://github.com/contributor) on GitHub",
    );
    expect(report).toContain(`Merged by: ${linearUser.url}`);
  });

  it("mentions the author instead when both have Linear accounts", () => {
    const attribution = matchAttribution(identity, [
      linearUser,
      {
        ...linearUser,
        gitHubUserId: "7",
        url: "https://linear.app/metabase/profiles/contributor",
      },
    ]);
    expect(attribution).toEqual({
      author: {
        login: "contributor",
        linearUrl: "https://linear.app/metabase/profiles/contributor",
      },
    });
  });

  it("uses the merger when the author is unknown or a bot", () => {
    for (const user of [undefined, { ...author, type: "Bot" }]) {
      expect(matchAttribution({ ...identity, user }, [linearUser])).toEqual({
        author: undefined,
        merger: { login: "maintainer", linearUrl: linearUser.url },
      });
    }
  });

  it("keeps GitHub attribution when neither person has a Linear account", () => {
    expect(matchAttribution(identity, [])).toEqual({
      author: { login: "contributor" },
      merger: undefined,
    });
  });

  it("does not mention the merger again for carried findings", () => {
    const cause = { sha: "a".repeat(40), subject: "Fix (#123)" };
    const report = formatReport([finding({ cause, carried: true })], {
      ...context,
      authors: new Map([[cause.sha, matchAttribution(identity, [linearUser])]]),
    });
    expect(report).not.toContain("linear.app");
    expect(report).toContain(
      "Author: [contributor](https://github.com/contributor) on GitHub",
    );
    expect(report).toContain(
      "Merged by: [maintainer](https://github.com/maintainer) on GitHub",
    );
  });
});

describe("cached GitHub identities", () => {
  const identity: GitHubAuthor = {
    user: { login: "contributor", id: 7, type: "User" },
    email: "contributor@example.com",
    merger: { login: "maintainer", id: 42, type: "User" },
  };
  const cause = { sha: "a".repeat(40), subject: "Fix (#123)" };

  it("looks up a commit once and preserves both identities across weekly runs", async () => {
    const lookup = jest.fn(
      async (_cause: NonNullable<Finding["cause"]>): Promise<GitHubAuthor> =>
        identity,
    );
    const attributed = await cacheAuthors(
      [finding({ cause }), finding({ cause, line: 20 })],
      lookup,
    );
    expect(lookup).toHaveBeenCalledTimes(1);
    expect(attributed.map(({ cause }) => cause?.author)).toEqual([
      identity,
      identity,
    ]);
    const stored: unknown = JSON.parse(JSON.stringify(attributed));
    expect(stored).toEqual(attributed);
    const carried = carryOver(
      [finding({ line: 30 })],
      attributed,
      "2026-12-03",
    );
    const next = await cacheAuthors(carried, lookup);
    expect(lookup).toHaveBeenCalledTimes(1);
    expect(next[0].cause?.author).toEqual(identity);
  });

  it("uses a cached identity even when another finding for the commit lacks one", async () => {
    const lookup = jest.fn(
      async (_cause: NonNullable<Finding["cause"]>): Promise<GitHubAuthor> => {
        throw new Error("unexpected lookup");
      },
    );
    const attributed = await cacheAuthors(
      [finding({ cause }), finding({ cause: { ...cause, author: identity } })],
      lookup,
    );
    expect(lookup).not.toHaveBeenCalled();
    expect(attributed[0].cause?.author).toEqual(identity);
  });

  it("retries failed lookups on the next run", async () => {
    const lookup = jest.fn(
      async (_cause: NonNullable<Finding["cause"]>): Promise<GitHubAuthor> =>
        identity,
    );
    lookup.mockRejectedValueOnce(new Error("GitHub unavailable"));
    const warn = jest.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const failed = await cacheAuthors([finding({ cause })], lookup);
      expect(failed[0].cause?.author).toBeUndefined();
      const retried = await cacheAuthors(failed, lookup);
      expect(lookup).toHaveBeenCalledTimes(2);
      expect(retried[0].cause?.author).toEqual(identity);
    } finally {
      warn.mockRestore();
    }
  });

  it("matches cached identities against current Linear accounts", () => {
    expect(matchAttribution(identity, []).merger).toBeUndefined();
    expect(
      matchAttribution(identity, [
        {
          gitHubUserId: "42",
          email: "maintainer@metabase.com",
          url: "https://linear.app/metabase/profiles/maintainer",
        },
      ]).merger,
    ).toEqual({
      login: "maintainer",
      linearUrl: "https://linear.app/metabase/profiles/maintainer",
    });
  });
});
