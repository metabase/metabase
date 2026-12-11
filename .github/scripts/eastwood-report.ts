// Turns the weekly Eastwood run's warnings into Linear reports that name the commit behind each finding,
// one issue for each target, and mention the author or merger of that commit.
//
//   bun eastwood-report.ts attribute <findings.json> <base-sha|""> <previous.json|""> <target>=<warnings.txt>...
//   bun eastwood-report.ts bisect-targets <findings.json>
//   bun eastwood-report.ts report <findings.json> <bisected.txt> <final.json> <report-dir>
//   bun eastwood-report.ts sync <target> <report.md> <final.json>
//
// A target is `source` or `tests`, the Eastwood alias that produced the warnings file (its `:out`).
// The base is the commit the previous weekly run linted, and `previous.json` holds what that run reported.
//
// `attribute` carries over the findings the previous run already reported, with their causes.
// It blames each new finding's line: a line changed since the base names its commit.
// The rest are left for `bisect-targets`, which lists one `<target> <namespace> <linter>` per line to bisect.
// The workflow writes each result to `bisected.txt` as `<target> <namespace> <linter> <sha>`.
// `report` folds those in, looks up each cause's author, and writes `<report-dir>/<target>.md` for each target.
// `sync` keeps one target's Linear issue up to date with its report.
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";

import { linear, reportIssue } from "./report-issue";

type Cause = { sha: string; subject: string; author?: GitHubAuthor };

/** A Linear account to mention, with the GitHub login when there is one, or only the login. */
export type Author = { linearUrl: string; login?: string } | { login: string };

/** The original author and, when they have no Linear account, the merger to mention. */
export type Attribution = { author?: Author; merger?: Author };

/** What each target lints, as its report names it. */
export const TARGETS = {
  source: "source code",
  tests: "tests",
} as const;

export type Target = keyof typeof TARGETS;

const isTarget = (target: string): target is Target =>
  Object.hasOwn(TARGETS, target);

export type Finding = {
  target: Target;
  file: string;
  line: number;
  column: number;
  linter: string;
  msg: string;
  /** The warning without its line and column, which stays the same when unrelated edits move the code. */
  key: string;
  namespace?: string;
  cause?: Cause;
  /** The date of the run that first reported it. */
  firstSeen?: string;
  /** True when the previous run reported it too. */
  carried?: boolean;
};

/** How many namespaces one run bisects. Each step lints the namespace in a fresh JVM. */
export const MAX_BISECTS = 3;
/** How many findings the report lists. */
export const MAX_LISTED = 300;
/** How long a listed message can be before it is cut. */
export const MAX_MSG = 300;

const WARNING = /^(.+?):(\d+):(\d+): ([a-z-]+)(?: \{:kind \S+\})?: (.*)$/;
const POSITION = /^(.+?):\d+:\d+: /;
const SOURCE_ROOT =
  /^(?:enterprise\/backend\/(?:src|test)|modules\/drivers\/[^/]+\/(?:src|test)|dev\/(?:src|test)|src|test)\/(.+)\.clj[cs]?$/;

/** The namespace a source file defines by Clojure's path convention, or undefined outside our source roots. */
export function namespaceOf(file: string): string | undefined {
  const match = SOURCE_ROOT.exec(file);
  return match?.[1].replaceAll("/", ".").replaceAll("_", "-");
}

/** Warnings from an Eastwood `:out` file. A line that is not a warning continues the previous message. */
export function parseWarnings(target: Target, text: string): Finding[] {
  const findings: Finding[] = [];
  for (const line of text.split("\n")) {
    const match = WARNING.exec(line);
    if (match) {
      const [, file, row, column, linter, msg] = match;
      findings.push({
        target,
        file,
        line: Number(row),
        column: Number(column),
        linter,
        msg,
        // eastwood-bisect-check.sh builds the same key with sed.
        key: line.replace(POSITION, "$1: "),
        namespace: namespaceOf(file),
      });
    } else if (line.trim() && !line.startsWith("Entering directory")) {
      const last = findings.at(-1);
      if (last) {
        last.msg += `\n${line}`;
      }
    }
  }
  return findings;
}

/** The items grouped by key, in the order each key first appears. */
function groupBy<T>(items: T[], keyOf: (item: T) => string): Map<string, T[]> {
  const groups = new Map<string, T[]>();
  for (const item of items) {
    const key = keyOf(item);
    const group = groups.get(key);
    if (group) {
      group.push(item);
    } else {
      groups.set(key, [item]);
    }
  }
  return groups;
}

/** What identifies a finding across runs. */
const matchKey = (finding: Finding) => `${finding.target} ${finding.key}`;

/** What one bisect covers, in the `<target> <namespace> <linter>` form the workflow passes around. */
const bisectKey = ({
  target,
  namespace,
  linter,
}: {
  target: string;
  namespace?: string;
  linter: string;
}) => `${target} ${namespace} ${linter}`;

/**
 * The current findings, with those the previous run reported marked as carried and given its cause and
 * first-seen date. Findings match by target and key, each previous one at most once.
 */
export function carryOver(
  current: Finding[],
  previous: Finding[],
  today: string,
): Finding[] {
  const unmatched = groupBy(previous, matchKey);
  return current.map((finding) => {
    const match = unmatched.get(matchKey(finding))?.shift();
    return match
      ? {
          ...finding,
          cause: match.cause,
          firstSeen: match.firstSeen,
          carried: true,
        }
      : { ...finding, firstSeen: today };
  });
}

/** One `<target> <namespace> <linter>` per new namespace and linter without a cause, at most MAX_BISECTS. */
export function bisectTargets(findings: Finding[]): string[] {
  const keys = findings
    .filter(
      (finding) => !finding.carried && !finding.cause && finding.namespace,
    )
    .map(bisectKey);
  return [...new Set(keys)].slice(0, MAX_BISECTS);
}

/** The findings with each bisected commit filled in where a new finding has no cause. */
export function applyBisected(
  findings: Finding[],
  bisected: string,
  subjectOf: (sha: string) => string,
): Finding[] {
  const culprits = new Map<string, string>();
  for (const line of bisected.split("\n")) {
    const [target, namespace, linter, sha] = line.trim().split(/\s+/);
    if (sha) {
      culprits.set(bisectKey({ target, namespace, linter }), sha);
    }
  }
  return findings.map((finding) => {
    const sha = culprits.get(bisectKey(finding));
    return finding.carried || finding.cause || !sha
      ? finding
      : { ...finding, cause: { sha, subject: subjectOf(sha) } };
  });
}

type ReportContext = {
  /** The target the findings come from. */
  target: Target;
  date: string;
  runUrl: string;
  /** `https://github.com/<owner>/<repo>` */
  repoUrl: string;
  headSha: string;
  /** The commit the previous run linted, or an empty string when there was none. */
  baseSha: string;
  /** The author and fallback merger for each cause, by its sha. */
  authors: Map<string, Attribution>;
};

const short = (sha: string) => sha.slice(0, 11);

/** The pull request a squash merge's subject ends with, as in `Fix things (#123)`, and the title before it. */
function pullRequestOf(
  subject: string,
): { title: string; number: string } | undefined {
  const match = /^(.*) \(#(\d+)\)$/.exec(subject);
  return match ? { title: match[1], number: match[2] } : undefined;
}

function causeLink(cause: Cause | undefined, repoUrl: string): string {
  if (!cause) {
    return "Cause not found";
  }
  const pr = pullRequestOf(cause.subject);
  return pr
    ? `[#${pr.number}](${repoUrl}/pull/${pr.number}) ${pr.title}`
    : `[\`${short(cause.sha)}\`](${repoUrl}/commit/${cause.sha}) ${cause.subject}`;
}

/**
 * A person's attribution line: a Linear mention when requested, otherwise their GitHub login.
 * Nothing when neither applies.
 */
function authorLine(
  label: string,
  author: Author,
  mention: boolean,
): string | undefined {
  // A bare profile URL is what Linear turns into a mention.
  if (mention && "linearUrl" in author) {
    return `${label}: ${author.linearUrl}`;
  }
  return author.login
    ? `${label}: [${author.login}](https://github.com/${author.login}) on GitHub`
    : undefined;
}

function message(finding: Finding): string {
  const flat = finding.msg.replace(/\s+/g, " ");
  return flat.length > MAX_MSG ? `${flat.slice(0, MAX_MSG)}…` : flat;
}

function item(finding: Finding, { repoUrl, headSha }: ReportContext): string {
  const where = `[\`${finding.file}:${finding.line}\`](${repoUrl}/blob/${headSha}/${finding.file}#L${finding.line})`;
  return `- ${where} \`${finding.linter}\`: ${message(finding)}`;
}

/** A cause's heading lines, then one line for each of its findings. */
type Group = { heading: string[]; items: string[] };

/**
 * Findings grouped under their cause, the biggest group first and no cause last.
 * Carried findings show when they were first seen, and name their author without a mention, so each weekly
 * rewrite doesn't ping them again.
 */
function byCause(
  findings: Finding[],
  context: ReportContext,
  carried: boolean,
): Group[] {
  const groups = groupBy(findings, (finding) => finding.cause?.sha ?? "");
  return [...groups.entries()]
    .sort(
      ([a, x], [b, y]) =>
        Number(a === "") - Number(b === "") || y.length - x.length,
    )
    .map(([, group]) => {
      const firstSeen = group
        .map((finding) => finding.firstSeen ?? "")
        .sort()[0];
      const seen = carried && firstSeen ? `, first seen ${firstSeen}` : "";
      const cause = group[0].cause;
      const attribution = cause && context.authors.get(cause.sha);
      const lines = [
        attribution?.author &&
          authorLine("Author", attribution.author, !carried),
        attribution?.merger &&
          authorLine("Merged by", attribution.merger, !carried),
      ].filter((line) => line !== undefined);
      return {
        heading: [
          `### ${causeLink(cause, context.repoUrl)}${seen}`,
          ...lines.flatMap((line) => ["", line]),
        ],
        items: group.map((finding) => item(finding, context)),
      };
    });
}

/**
 * The Linear description for one target's findings: new ones, then those still open, each grouped under its
 * likely cause and that cause's author.
 */
export function formatReport(
  findings: Finding[],
  context: ReportContext,
): string {
  const { date, runUrl, repoUrl, baseSha } = context;
  const scope = TARGETS[context.target];
  const fresh = findings.filter((finding) => !finding.carried);
  const open = findings.filter((finding) => finding.carried);

  const lines = [
    `> Generated by [\`eastwood.yml\`](${repoUrl}/blob/master/.github/workflows/eastwood.yml). Each weekly run replaces this description, so edits here are lost: comment instead.`,
    "",
  ];
  const sections: [string, Group[]][] = [];
  if (baseSha) {
    lines.push(
      `The weekly Eastwood run found **${findings.length} findings** in the ${scope} on ${date} ([run](${runUrl})): ${fresh.length} new since the previous run at [\`${short(baseSha)}\`](${repoUrl}/commit/${baseSha}).`,
      `A new finding on a line changed since then is listed under that change. The rest are bisected, up to ${MAX_BISECTS} namespaces a run.`,
    );
    sections.push(
      ["New since the previous run", byCause(fresh, context, false)],
      ["Still open", byCause(open, context, true)],
    );
  } else {
    lines.push(
      `The weekly Eastwood run found **${findings.length} findings** in the ${scope} on ${date} ([run](${runUrl})).`,
      "No earlier run left a report to compare with, so each finding is listed under the commit that last changed its line.",
    );
    sections.push(["Findings", byCause(findings, context, false)]);
  }

  let budget = MAX_LISTED;
  for (const [title, groups] of sections) {
    if (groups.length === 0 || budget <= 0) {
      continue;
    }
    lines.push("", `## ${title}`);
    for (const { heading, items } of groups) {
      if (budget <= 0) {
        break;
      }
      lines.push("", ...heading, "", ...items.slice(0, budget));
      budget -= items.length;
    }
  }
  if (findings.length > MAX_LISTED) {
    lines.push("", `…and ${findings.length - MAX_LISTED} more in the run.`);
  }
  return lines.join("\n");
}

/**
 * The report for each target, from its own findings.
 * A target without findings gets an empty report, which closes its issue.
 */
export function reportsByTarget(
  findings: Finding[],
  context: Omit<ReportContext, "target">,
): Record<Target, string> {
  const report = (target: Target) => {
    const ofTarget = findings.filter((finding) => finding.target === target);
    return ofTarget.length === 0
      ? ""
      : formatReport(ofTarget, { ...context, target });
  };
  return { source: report("source"), tests: report("tests") };
}

function git(...args: string[]): string {
  return execFileSync("git", args, { encoding: "utf8" }).trim();
}

function isAncestor(sha: string, of: string): boolean {
  try {
    git("merge-base", "--is-ancestor", sha, of);
    return true;
  } catch {
    return false;
  }
}

function blame(finding: Finding): string | undefined {
  try {
    const porcelain = git(
      "blame",
      "--porcelain",
      "-L",
      `${finding.line},${finding.line}`,
      "HEAD",
      "--",
      finding.file,
    );
    return porcelain.split(" ")[0];
  } catch {
    return undefined;
  }
}

const subjectOf = (sha: string) => git("log", "-1", "--format=%s", sha);

/**
 * The findings with each new one blamed on the last change to its line.
 * With a base, only a change since the base counts.
 */
function attribute(findings: Finding[], baseSha: string): Finding[] {
  return findings.map((finding) => {
    if (finding.carried) {
      return finding;
    }
    const sha = blame(finding);
    const blamed = sha && (!baseSha || !isAncestor(sha, baseSha));
    return blamed
      ? { ...finding, cause: { sha, subject: subjectOf(sha) } }
      : finding;
  });
}

export type GitHubUser = { login: string; id: number; type: string };

/** Who opened a pull request or wrote a commit: their GitHub account, if any, and the commit's email. */
export type GitHubAuthor = {
  user?: GitHubUser;
  merger?: GitHubUser;
  /** The commit's author email, which matches a Linear account that has no GitHub link. */
  email: string;
};

export type LinearUser = {
  gitHubUserId?: string | null;
  email: string;
  url: string;
};

/**
 * The author to name for a cause: a Linear account when one matches, with their GitHub login when they have one.
 * Nobody for a bot, or for a commit whose email matches neither a GitHub nor a Linear account.
 */
export function matchAuthor(
  { user, email }: GitHubAuthor,
  users: LinearUser[],
): Author | undefined {
  if (user?.type === "Bot") {
    return undefined;
  }
  const linearUser =
    (user && users.find((u) => u.gitHubUserId === String(user.id))) ??
    users.find((u) => u.email.toLowerCase() === email.toLowerCase());
  const gitHub = user && { login: user.login };
  return linearUser ? { linearUrl: linearUser.url, ...gitHub } : gitHub;
}

/** The author to name and, if needed, the merger whose Linear account receives the mention. */
export function matchAttribution(
  identity: GitHubAuthor,
  users: LinearUser[],
): Attribution {
  const author = matchAuthor(identity, users);
  if (author && "linearUrl" in author) {
    return { author };
  }
  const merger = identity.merger;
  const linearUser =
    merger?.type === "User"
      ? users.find((user) => user.gitHubUserId === String(merger.id))
      : undefined;
  return {
    author,
    merger:
      merger && linearUser
        ? { login: merger.login, linearUrl: linearUser.url }
        : undefined,
  };
}

/** The REST response for a path in this repository, or undefined when there is nothing there. */
async function github<T>(path: string): Promise<T | undefined> {
  const response = await fetch(
    `${process.env.GITHUB_API_URL ?? "https://api.github.com"}/repos/${process.env.GITHUB_REPOSITORY}/${path}`,
    {
      headers: {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${process.env.GH_TOKEN}`,
      },
    },
  );
  if (response.status === 404) {
    return undefined;
  }
  if (!response.ok) {
    throw new Error(`GitHub API error ${response.status} for ${path}`);
  }
  // The documented REST response; callers read only the fields they name.
  return (await response.json()) as T;
}

/** The pull request's author when the subject names one, as a squash merge does, else the commit's. */
async function gitHubAuthor(cause: Cause): Promise<GitHubAuthor> {
  const pr = pullRequestOf(cause.subject);
  // A `(#N)` that names an issue rather than a pull request falls back to the commit.
  const pull =
    pr &&
    (await github<{ user: GitHubUser | null; merged_by: GitHubUser | null }>(
      `pulls/${pr.number}`,
    ));
  // A commit's author is null when its email belongs to no GitHub account.
  const user = pull
    ? pull.user
    : (await github<{ author: GitHubUser | null }>(`commits/${cause.sha}`))
        ?.author;
  return {
    user: user ?? undefined,
    merger: pull ? (pull.merged_by ?? undefined) : undefined,
    email: git("log", "-1", "--format=%ae", cause.sha),
  };
}

async function linearUsers(): Promise<LinearUser[]> {
  const users: LinearUser[] = [];
  let after: string | null = null;
  do {
    const page: {
      users: {
        nodes: LinearUser[];
        pageInfo: { hasNextPage: boolean; endCursor: string | null };
      };
    } = await linear(
      `query($after: String) {
        users(first: 250, after: $after, filter: { active: { eq: true } }) {
          nodes { gitHubUserId email url }
          pageInfo { hasNextPage endCursor }
        }
      }`,
      { after },
    );
    users.push(...page.users.nodes);
    after = page.users.pageInfo.hasNextPage
      ? page.users.pageInfo.endCursor
      : null;
  } while (after);
  return users;
}

/** Findings with successful GitHub identity lookups cached on each cause. Failed lookups are retried next run. */
export async function cacheAuthors(
  findings: Finding[],
  lookupAuthor: (cause: Cause) => Promise<GitHubAuthor> = gitHubAuthor,
): Promise<Finding[]> {
  const causes = new Map<string, Cause>();
  const identities = new Map<string, GitHubAuthor>();
  for (const { cause } of findings) {
    if (cause) {
      causes.set(cause.sha, cause);
      if (cause.author) {
        identities.set(cause.sha, cause.author);
      }
    }
  }
  for (const cause of causes.values()) {
    if (!identities.has(cause.sha)) {
      try {
        identities.set(cause.sha, await lookupAuthor(cause));
      } catch (error) {
        console.warn(`Couldn't find the author of ${cause.sha}: ${error}`);
      }
    }
  }
  return findings.map((finding) => {
    const cause = finding.cause;
    const author = cause && identities.get(cause.sha);
    return cause && author
      ? { ...finding, cause: { ...cause, author } }
      : finding;
  });
}

/** Findings with cached identities, and their attribution against current Linear accounts. */
async function authorsOf(findings: Finding[]): Promise<{
  findings: Finding[];
  authors: Map<string, Attribution>;
}> {
  let users: LinearUser[] = [];
  try {
    users = process.env.LINEAR_API_KEY ? await linearUsers() : [];
  } catch (error) {
    // A report without mentions still helps, so the lookups don't fail the run.
    console.warn(
      `Couldn't list Linear users, so no author is mentioned: ${error}`,
    );
  }
  const attributed = await cacheAuthors(findings);
  const authors = new Map<string, Attribution>();
  for (const { cause } of attributed) {
    if (cause?.author && !authors.has(cause.sha)) {
      authors.set(cause.sha, matchAttribution(cause.author, users));
    }
  }
  return { findings: attributed, authors };
}

const readText = (file: string) =>
  file && existsSync(file) ? readFileSync(file, "utf8") : "";

const readFindings = (file: string): Finding[] => {
  const text = readText(file);
  return text ? JSON.parse(text) : [];
};

const writeFindings = (file: string, findings: Finding[]) =>
  writeFileSync(file, JSON.stringify(findings, null, 2));

async function main([command, ...args]: string[]) {
  const env = process.env;
  const today = new Date().toISOString().slice(0, 10);
  switch (command) {
    case "attribute": {
      const [out, baseSha, previous, ...inputs] = args;
      const current = inputs.flatMap((input) => {
        const [target, file] = input.split("=");
        if (!isTarget(target)) {
          throw new Error(`Unknown target: ${target}`);
        }
        return parseWarnings(target, readText(file));
      });
      const findings = carryOver(current, readFindings(previous), today);
      writeFindings(out, attribute(findings, baseSha));
      return;
    }
    case "bisect-targets":
      for (const target of bisectTargets(readFindings(args[0]))) {
        console.log(target);
      }
      return;
    case "report": {
      const [file, bisected, out, dir] = args;
      const { findings, authors } = await authorsOf(
        applyBisected(readFindings(file), readText(bisected), subjectOf),
      );
      writeFindings(out, findings);
      const reports = reportsByTarget(findings, {
        date: today,
        runUrl: env.RUN_URL ?? "",
        repoUrl: `${env.GITHUB_SERVER_URL}/${env.GITHUB_REPOSITORY}`,
        headSha: env.GITHUB_SHA ?? "",
        baseSha: env.BASE_SHA ?? "",
        authors,
      });
      mkdirSync(dir, { recursive: true });
      for (const [target, report] of Object.entries(reports)) {
        writeFileSync(`${dir}/${target}.md`, report);
      }
      return;
    }
    case "sync": {
      const [target, report, file] = args;
      if (!isTarget(target)) {
        throw new Error(`Unknown target: ${target}`);
      }
      const scope = TARGETS[target];
      const findings = readFindings(file).filter(
        (finding) => finding.target === target,
      );
      // Without a previous report, every finding looks new, so an update says nothing.
      const fresh = env.BASE_SHA
        ? findings.filter((finding) => !finding.carried).length
        : 0;
      return reportIssue({
        title: `metabase/metabase Eastwood report: ${scope}`,
        report: readText(report).trim(),
        opened: (link) =>
          `:broom: The weekly Eastwood run found ${findings.length} findings in the metabase/metabase ${scope}: ${link}`,
        updated: (link) =>
          fresh > 0
            ? `:broom: The weekly Eastwood run found ${fresh} new findings in the metabase/metabase ${scope}, ${findings.length} in all: ${link}`
            : undefined,
        closed: (link) =>
          `:white_check_mark: Eastwood passes again on the metabase/metabase ${scope}, closed ${link}`,
        closedComment: `Eastwood passes on the ${scope} as of ${env.RUN_URL}`,
      });
    }
    default:
      throw new Error(`Unknown command: ${command}`);
  }
}

// `import.meta.main` keeps the specs, which import the helpers above, from running the script.
if ((import.meta as ImportMeta & { main?: boolean }).main) {
  main(process.argv.slice(2)).catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
}
