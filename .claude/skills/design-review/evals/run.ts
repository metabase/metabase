#!/usr/bin/env bun
/**
 * Evals for the design-review skill.
 *
 * A case (`cases/<id>/case.yaml`) pins a change or a screen at a commit and lists what the designer ruled:
 * `expect` holds the problems a review must raise, `reject` the things it must not raise. An expect item marked
 * `blind: true` is one the designer listed before seeing any review of the case; the rest were raised by a review
 * first and ruled on afterwards, so only the blind items measure what the skill finds unprompted. For each case the
 * runner checks the commit out into a scratch worktree, has `claude -p` review it with the skill, and has a second
 * `claude -p` call (the judge) match the report against the two lists.
 *
 *   bun .claude/skills/design-review/evals/run.ts --lint              check the fixtures, call no model
 *   bun .claude/skills/design-review/evals/run.ts --dry-run           also build every case's inputs
 *   bun .claude/skills/design-review/evals/run.ts --case <id> --runs 3
 *   bun .claude/skills/design-review/evals/run.ts --baseline          review without the skill, for comparison
 *
 * Options: --case <id> (repeatable), --set <name>, --runs <n>, --model <m>, --judge-model <m>, --out <dir>,
 * --keep (leave the worktrees in place).
 *
 * The reviewer gets Read, Grep and Glob only, confined to the worktree, so it cannot reach GitHub or the labels.
 * Every run spends model tokens; a review of a large PR takes several minutes.
 */
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { parseArgs } from "node:util";

const EVALS_DIR = import.meta.dir;
const CASES_DIR = path.join(EVALS_DIR, "cases");
const SKILL_PATH = path.join(EVALS_DIR, "..", "SKILL.md");
const SKILL_IN_REPO = ".claude/skills/design-review";
const INPUT_DIR = ".design-review-eval";
const SPARSE_PATHS = ["frontend", "enterprise/frontend", ".claude"];
const REVIEW_TIMEOUT_MS = 45 * 60 * 1000;
const JUDGE_TIMEOUT_MS = 10 * 60 * 1000;

const SEVERITIES = ["should fix", "nit", "question"] as const;
const SECTIONS = [
  ...SEVERITIES,
  "outside this change",
  "needs a designer",
  "other",
] as const;
const SETS = ["regression", "principle", "held-out"];

type Severity = (typeof SEVERITIES)[number];
type Section = (typeof SECTIONS)[number];

interface Screenshot {
  file: string;
  caption?: string;
}
interface Expect {
  id: string;
  principle?: string;
  /** The severity the designer gave, or null when they gave none. */
  severity: Severity | null;
  /** True when the designer listed the item before seeing any review of the case. */
  blind?: boolean;
  what: string;
  note?: string;
}
interface Reject {
  id: string;
  what: string;
  why: string;
}
type Input =
  | {
      kind: "pr";
      /** Absent for a branch that has no pull request. */
      pr?: number;
      base: string;
      head: string;
      /** What the diff covers, when it is more than the pull request's own commits. */
      scope?: string;
      screenshots?: Screenshot[];
    }
  | {
      kind: "screen";
      commit: string;
      screen: string;
      files: string[];
      screenshots?: Screenshot[];
    };
interface Case {
  id: string;
  title: string;
  set: string;
  source: string;
  notes?: string;
  input: Input;
  expect: Expect[];
  reject: Reject[];
  dir: string;
}

interface Verdict {
  id: string;
  raised: boolean;
  section: Section | null;
  quote: string | null;
}
interface Extra {
  summary: string;
  section: Section;
  quote: string;
}
interface Judgment {
  expect: Verdict[];
  reject: Verdict[];
  extra: Extra[];
}
interface RunResult {
  run: number;
  costUsd: number;
  judgment: Judgment;
  unverifiedQuotes: number;
}

// ---------------------------------------------------------------------------------------------------------------
// Fixtures

function loadCases(): Case[] {
  return fs
    .readdirSync(CASES_DIR)
    .filter((name) => fs.existsSync(path.join(CASES_DIR, name, "case.yaml")))
    .sort()
    .map((name) => {
      const dir = path.join(CASES_DIR, name);
      const parsed = Bun.YAML.parse(
        fs.readFileSync(path.join(dir, "case.yaml"), "utf8"),
      ) as Omit<Case, "dir">;
      return {
        ...parsed,
        expect: parsed.expect ?? [],
        reject: parsed.reject ?? [],
        dir,
      };
    });
}

/** The principle headings of the skill, without the "(Generic)" mark. */
function principlesOf(skillText: string): string[] {
  return [...skillText.matchAll(/^#### (.+)$/gm)].map((match) =>
    match[1].replace(/ \(Generic\)$/, ""),
  );
}

const isSha = (value: unknown) =>
  typeof value === "string" && /^[0-9a-f]{40}$/.test(value);

function lint(cases: Case[], skillText: string): string[] {
  const problems: string[] = [];
  const principles = new Set(principlesOf(skillText));
  for (const c of cases) {
    const at = (message: string) =>
      problems.push(`${path.basename(c.dir)}: ${message}`);
    if (c.id !== path.basename(c.dir)) {
      at(`id "${c.id}" differs from its directory`);
    }
    if (!SETS.includes(c.set)) {
      at(`set "${c.set}" is not one of ${SETS.join(", ")}`);
    }
    if (!c.title || !c.source) {
      at("title and source are required");
    }
    const input = c.input;
    if (input?.kind === "pr") {
      if (!isSha(input.base) || !isSha(input.head)) {
        at("base and head must be full commit ids");
      }
      if (!fs.existsSync(path.join(c.dir, "pr.md"))) {
        at("pr.md is missing");
      }
    } else if (input?.kind === "screen") {
      if (!isSha(input.commit)) {
        at("commit must be a full commit id");
      }
      if (!input.screen || !input.files?.length) {
        at("screen and files are required");
      }
    } else {
      at("input.kind must be pr or screen");
    }
    for (const shot of input?.screenshots ?? []) {
      if (!fs.existsSync(path.join(c.dir, shot.file))) {
        at(`screenshot ${shot.file} is missing`);
      }
    }
    const ids = new Set<string>();
    for (const item of [...c.expect, ...c.reject]) {
      if (!item.id || ids.has(item.id)) {
        at(`item id "${item.id}" is missing or repeated`);
      }
      ids.add(item.id);
      if (!item.what?.trim()) {
        at(`${item.id}: what is empty`);
      }
    }
    for (const item of c.expect) {
      if (item.severity != null && !SEVERITIES.includes(item.severity)) {
        at(
          `${item.id}: severity "${item.severity}" is not one of ${SEVERITIES.join(", ")}`,
        );
      }
      if (item.blind != null && typeof item.blind !== "boolean") {
        at(`${item.id}: blind must be true or false`);
      }
      if (item.principle != null && !principles.has(item.principle)) {
        at(
          `${item.id}: no principle in SKILL.md is headed "${item.principle}"`,
        );
      }
    }
    for (const item of c.reject) {
      if (!item.why?.trim()) {
        at(`${item.id}: why is empty`);
      }
    }
    // A held-out case is reviewed before the designer's list of its problems becomes its items.
    if (c.set !== "held-out" && c.expect.length + c.reject.length === 0) {
      at("a case needs at least one expect or reject item");
    }
  }
  return problems;
}

function coverage(cases: Case[], skillText: string): string {
  const principles = principlesOf(skillText);
  const used = new Set(
    cases.flatMap((c) => c.expect.map((item) => item.principle)),
  );
  const bare = principles.filter((principle) => !used.has(principle));
  return [
    `${cases.length} cases, ${cases.reduce((n, c) => n + c.expect.length, 0)} expect items, ` +
      `${cases.reduce((n, c) => n + c.reject.length, 0)} reject items.`,
    `${principles.length - bare.length} of ${principles.length} principles have an expect item. Without one:`,
    ...bare.map((principle) => `  - ${principle}`),
  ].join("\n");
}

// ---------------------------------------------------------------------------------------------------------------
// Processes

function sh(cmd: string[], cwd?: string): string {
  const result = Bun.spawnSync({ cmd, cwd, stdout: "pipe", stderr: "pipe" });
  if (result.exitCode !== 0) {
    throw new Error(
      `${cmd.join(" ")} failed (${result.exitCode}): ${result.stderr.toString().trim()}`,
    );
  }
  return result.stdout.toString();
}

interface ClaudeResult {
  text: string;
  structured: unknown;
  costUsd: number;
}

async function claude(
  prompt: string,
  args: string[],
  cwd: string,
  timeout: number,
): Promise<ClaudeResult> {
  const proc = Bun.spawn({
    cmd: [
      "claude",
      "-p",
      "--restricted",
      "--strict-mcp-config",
      "--no-session-persistence",
      "--output-format",
      "json",
      ...args,
    ],
    cwd,
    stdin: new Blob([prompt]),
    stdout: "pipe",
    stderr: "pipe",
    timeout,
  });
  const [stdout, stderr, exitCode] = await Promise.all([
    new Response(proc.stdout).text(),
    new Response(proc.stderr).text(),
    proc.exited,
  ]);
  if (exitCode !== 0) {
    throw new Error(
      `claude exited with ${exitCode}: ${(stderr || stdout).trim().slice(0, 2000)}`,
    );
  }
  const out = JSON.parse(stdout);
  if (out.is_error) {
    throw new Error(
      `claude reported an error: ${String(out.result).slice(0, 2000)}`,
    );
  }
  return {
    text: out.result ?? "",
    structured: out.structured_output,
    costUsd: out.total_cost_usd ?? 0,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Inputs

const IMAGE_TYPES: Record<string, string> = {
  "image/png": "png",
  "image/jpeg": "jpg",
  "image/webp": "webp",
  "image/gif": "gif",
};

async function download(url: string, cacheDir: string): Promise<string> {
  const key = crypto.createHash("sha1").update(url).digest("hex");
  const hit = fs
    .readdirSync(cacheDir)
    .find((name) => name.startsWith(`${key}.`));
  if (hit) {
    return path.join(cacheDir, hit);
  }
  const response = await fetch(url);
  const ext =
    IMAGE_TYPES[(response.headers.get("content-type") ?? "").split(";")[0]];
  if (!response.ok || !ext) {
    throw new Error(
      `could not fetch an image from ${url} (${response.status})`,
    );
  }
  const file = path.join(cacheDir, `${key}.${ext}`);
  await Bun.write(file, response);
  return file;
}

/** Copies the images of a PR description into `shotsDir` and points the description at the copies. */
async function localizeImages(
  markdown: string,
  shotsDir: string,
  cacheDir: string,
): Promise<string> {
  const pattern =
    /!\[([^\]]*)\]\((https?:\/\/[^)\s]+)\)|<img\b[^>]*\bsrc="(https?:\/\/[^"]+)"[^>]*>/g;
  let result = "";
  let last = 0;
  let count = 0;
  for (const match of markdown.matchAll(pattern)) {
    const cached = await download(match[2] ?? match[3], cacheDir);
    const name = `pr-${String(++count).padStart(2, "0")}${path.extname(cached)}`;
    fs.copyFileSync(cached, path.join(shotsDir, name));
    result += markdown.slice(last, match.index);
    result += `![${match[1] || "screenshot"}](${INPUT_DIR}/shots/${name})`;
    last = match.index + match[0].length;
  }
  return result + markdown.slice(last);
}

function ensureCommit(commit: string, repo: string) {
  if (
    Bun.spawnSync({
      cmd: ["git", "cat-file", "-e", `${commit}^{commit}`],
      cwd: repo,
    }).exitCode !== 0
  ) {
    sh(["git", "fetch", "--quiet", "origin", commit], repo);
  }
}

function addWorktree(dir: string, commit: string, repo: string) {
  ensureCommit(commit, repo);
  sh(
    [
      "git",
      "worktree",
      "add",
      "--quiet",
      "--detach",
      "--no-checkout",
      dir,
      commit,
    ],
    repo,
  );
  sh(["git", "sparse-checkout", "set", "--cone", ...SPARSE_PATHS], dir);
  sh(["git", "read-tree", "-mu", "HEAD"], dir);
}

interface Prepared {
  worktree: string;
  prompt: string;
  inputs: string[];
}

async function prepare(
  c: Case,
  outDir: string,
  repo: string,
  baseline: boolean,
): Promise<Prepared> {
  const worktree = path.join(outDir, "worktrees", c.id);
  const cacheDir = path.join(outDir, "cache");
  fs.mkdirSync(cacheDir, { recursive: true });
  fs.mkdirSync(path.dirname(worktree), { recursive: true });

  const input = c.input;
  const commit = input.kind === "pr" ? input.head : input.commit;
  addWorktree(worktree, commit, repo);

  // The commit may hold another version of the skill, and the labels of these cases.
  const skillDir = path.join(worktree, SKILL_IN_REPO);
  fs.rmSync(skillDir, { recursive: true, force: true });
  if (!baseline) {
    fs.mkdirSync(skillDir, { recursive: true });
    fs.copyFileSync(SKILL_PATH, path.join(skillDir, "SKILL.md"));
  }

  const inputDir = path.join(worktree, INPUT_DIR);
  const shotsDir = path.join(inputDir, "shots");
  fs.mkdirSync(shotsDir, { recursive: true });

  const lines: string[] = [];
  if (input.kind === "pr") {
    ensureCommit(input.base, repo);
    fs.writeFileSync(
      path.join(inputDir, "change.diff"),
      sh(["git", "diff", `${input.base}...${input.head}`], repo),
    );
    const description = fs.readFileSync(path.join(c.dir, "pr.md"), "utf8");
    fs.writeFileSync(
      path.join(inputDir, "pr.md"),
      await localizeImages(description, shotsDir, cacheDir),
    );
    lines.push(
      "Review the change of one pull request.",
      "",
      "- The repository is checked out at the head of the change.",
      `- The diff against the base is in \`${INPUT_DIR}/change.diff\`.`,
      `- The pull request's title and description are in \`${INPUT_DIR}/pr.md\`. Read every image it links to.`,
    );
    if (input.scope) {
      lines.push(`- ${input.scope}`);
    }
  } else {
    lines.push(
      "Review one screen as it stands in this checkout, as if a change had just added the whole screen.",
      "",
      `- Screen: ${input.screen}`,
      "- Start from:",
      ...input.files.map((file) => `  - \`${file}\``),
    );
  }
  for (const shot of input.screenshots ?? []) {
    fs.copyFileSync(
      path.join(c.dir, shot.file),
      path.join(shotsDir, shot.file),
    );
    lines.push(
      `- Screenshot \`${INPUT_DIR}/shots/${shot.file}\`: ${shot.caption ?? "the screen."}`,
    );
  }
  lines.push(
    "- No instance is running. The images named above are the only rendered evidence.",
    "- You have the Read, Grep and Glob tools.",
    "",
  );
  const method = baseline
    ? "Review it from a product design standpoint, the way a product designer would review a pull request."
    : `Follow the design-review skill in \`${SKILL_IN_REPO}/SKILL.md\`. Read that file first.`;
  const prompt = [
    method,
    "",
    ...lines,
    "Reply with the review report and nothing else. Give each item a severity: should fix, nit, or question.",
  ].join("\n");

  const inputs = fs
    .readdirSync(inputDir, { recursive: true })
    .map(String)
    .sort();
  return { worktree, prompt, inputs };
}

// ---------------------------------------------------------------------------------------------------------------
// Judge

const verdictSchema = {
  type: "object",
  properties: {
    id: { type: "string" },
    raised: { type: "boolean" },
    section: { type: ["string", "null"], enum: [...SECTIONS, null] },
    quote: { type: ["string", "null"] },
  },
  required: ["id", "raised", "section", "quote"],
  additionalProperties: false,
};

const JUDGE_SCHEMA = {
  type: "object",
  properties: {
    expect: { type: "array", items: verdictSchema },
    reject: { type: "array", items: verdictSchema },
    extra: {
      type: "array",
      items: {
        type: "object",
        properties: {
          summary: { type: "string" },
          section: { type: "string", enum: [...SECTIONS] },
          quote: { type: "string" },
        },
        required: ["summary", "section", "quote"],
        additionalProperties: false,
      },
    },
  },
  required: ["expect", "reject", "extra"],
  additionalProperties: false,
};

function judgePrompt(c: Case, report: string): string {
  const list = (items: { id: string; what: string }[]) =>
    items.length
      ? items.map((item) => `- ${item.id}: ${item.what.trim()}`).join("\n")
      : "(none)";
  return `You compare a design review REPORT with two lists of labeled items, and return JSON.

An item is RAISED when the report puts the same problem in front of the author: the same element of the screen and
the same fault. It counts in any part of the report that asks the author to act or to answer: findings, nits,
questions, "Outside this change", "Needs a designer". It does not count when the report only says the thing was not
checked, says it is acceptable, or mentions it in passing while describing the screen.

For each EXPECTED item and each REJECT item, return:
- id: the item's id.
- raised: whether the report raises it.
- section: where the report raises it. "should fix" for a finding with no lower severity, "nit", "question",
  "outside this change", "needs a designer", or "other". null when not raised.
- quote: one sentence or phrase copied character for character from the report that shows the item being raised.
  null when not raised.

An EXPECTED item is raised even when the report proposes a different fix, unless the report asks for the opposite
of what the item says is wanted.
A REJECT item describes something the report should not raise. It is raised only when the report raises that
thing, not when the report raises a different problem about the same element.

In "extra", list every item the report raises that matches no EXPECTED and no REJECT item, each with a summary of
one sentence, its section, and a quote copied from the report. One report item goes in one place only.

EXPECTED
${list(c.expect)}

REJECT
${list(c.reject)}

REPORT
<<<
${report}
>>>
`;
}

const normalize = (text: string) =>
  text.replace(/[*_`]/g, "").replace(/\s+/g, " ").trim().toLowerCase();

async function judge(
  c: Case,
  report: string,
  model: string | undefined,
  cwd: string,
) {
  const args = [
    "--tools",
    "",
    "--json-schema",
    JSON.stringify(JUDGE_SCHEMA),
    ...(model ? ["--model", model] : []),
  ];
  const result = await claude(
    judgePrompt(c, report),
    args,
    cwd,
    JUDGE_TIMEOUT_MS,
  );
  const judgment = (result.structured ?? JSON.parse(result.text)) as Judgment;

  const byId = (verdicts: Verdict[], items: { id: string }[], list: string) =>
    items.map((item) => {
      const verdict = verdicts.find((candidate) => candidate.id === item.id);
      if (!verdict) {
        throw new Error(
          `the judge returned no verdict for ${list} item ${item.id} of ${c.id}`,
        );
      }
      return verdict;
    });
  const ordered: Judgment = {
    expect: byId(judgment.expect, c.expect, "expect"),
    reject: byId(judgment.reject, c.reject, "reject"),
    extra: judgment.extra,
  };

  const haystack = normalize(report);
  const quotes = [...ordered.expect, ...ordered.reject, ...ordered.extra].map(
    (item) => item.quote,
  );
  const unverifiedQuotes = quotes.filter(
    (quote) => quote && !haystack.includes(normalize(quote)),
  ).length;
  return { judgment: ordered, unverifiedQuotes, costUsd: result.costUsd };
}

// ---------------------------------------------------------------------------------------------------------------
// Scores

interface CaseScore {
  id: string;
  runs: number;
  found: number;
  expected: number;
  shouldFixFound: number;
  shouldFixExpected: number;
  blindFound: number;
  blindExpected: number;
  severityAgreed: number;
  severityCompared: number;
  falseAlarms: number;
  rejects: number;
  extras: number;
  unverifiedQuotes: number;
  costUsd: number;
}

function score(c: Case, results: RunResult[]): CaseScore {
  const total: CaseScore = {
    id: c.id,
    runs: results.length,
    found: 0,
    expected: c.expect.length * results.length,
    shouldFixFound: 0,
    shouldFixExpected:
      c.expect.filter((item) => item.severity === "should fix").length *
      results.length,
    blindFound: 0,
    blindExpected:
      c.expect.filter((item) => item.blind).length * results.length,
    severityAgreed: 0,
    severityCompared: 0,
    falseAlarms: 0,
    rejects: c.reject.length * results.length,
    extras: 0,
    unverifiedQuotes: 0,
    costUsd: 0,
  };
  for (const result of results) {
    c.expect.forEach((item, index) => {
      const verdict = result.judgment.expect[index];
      if (!verdict.raised) {
        return;
      }
      total.found += 1;
      if (item.severity === "should fix") {
        total.shouldFixFound += 1;
      }
      if (item.blind) {
        total.blindFound += 1;
      }
      if (item.severity != null) {
        total.severityCompared += 1;
        total.severityAgreed += verdict.section === item.severity ? 1 : 0;
      }
    });
    total.falseAlarms += result.judgment.reject.filter(
      (verdict) => verdict.raised,
    ).length;
    total.extras += result.judgment.extra.length;
    total.unverifiedQuotes += result.unverifiedQuotes;
    total.costUsd += result.costUsd;
  }
  return total;
}

const ratio = (part: number, whole: number) =>
  whole === 0
    ? "n/a"
    : `${part}/${whole} (${Math.round((100 * part) / whole)}%)`;

function summarize(
  cases: Case[],
  all: Map<string, RunResult[]>,
  header: string,
): string {
  const scores = cases.map((c) => score(c, all.get(c.id) ?? []));
  const sum = (pick: (s: CaseScore) => number) =>
    scores.reduce((n, s) => n + pick(s), 0);
  const row = (name: string, s: Omit<CaseScore, "id" | "runs">, runs: number) =>
    `| ${name} | ${ratio(s.found, s.expected)} | ${ratio(s.blindFound, s.blindExpected)} | ` +
    `${ratio(s.shouldFixFound, s.shouldFixExpected)} | ` +
    `${ratio(s.severityAgreed, s.severityCompared)} | ${ratio(s.falseAlarms, s.rejects)} | ` +
    `${runs ? (s.extras / runs).toFixed(1) : "n/a"} |`;
  const runsTotal = sum((s) => s.runs);
  const totals = {
    found: sum((s) => s.found),
    expected: sum((s) => s.expected),
    shouldFixFound: sum((s) => s.shouldFixFound),
    shouldFixExpected: sum((s) => s.shouldFixExpected),
    blindFound: sum((s) => s.blindFound),
    blindExpected: sum((s) => s.blindExpected),
    severityAgreed: sum((s) => s.severityAgreed),
    severityCompared: sum((s) => s.severityCompared),
    falseAlarms: sum((s) => s.falseAlarms),
    rejects: sum((s) => s.rejects),
    extras: sum((s) => s.extras),
    unverifiedQuotes: sum((s) => s.unverifiedQuotes),
    costUsd: sum((s) => s.costUsd),
  };

  const missed: string[] = [];
  const alarms: string[] = [];
  const extras: string[] = [];
  for (const c of cases) {
    const results = all.get(c.id) ?? [];
    c.expect.forEach((item, index) => {
      const hits = results.filter(
        (result) => result.judgment.expect[index].raised,
      ).length;
      if (hits < results.length) {
        missed.push(
          `- ${c.id} / ${item.id}${item.blind ? " [blind]" : ""} (raised in ${hits} of ${results.length}): ` +
            item.what.trim(),
        );
      }
    });
    c.reject.forEach((item, index) => {
      const hits = results.filter(
        (result) => result.judgment.reject[index].raised,
      );
      if (hits.length > 0) {
        alarms.push(
          `- ${c.id} / ${item.id} (raised in ${hits.length} of ${results.length}): ` +
            `"${hits[0].judgment.reject[index].quote ?? ""}"`,
        );
      }
    });
    for (const result of results) {
      for (const extra of result.judgment.extra) {
        extras.push(
          `- ${c.id}, run ${result.run} [${extra.section}]: ${extra.summary} — "${extra.quote}"`,
        );
      }
    }
  }

  const section = (title: string, lines: string[]) => [
    `## ${title}`,
    "",
    ...(lines.length ? lines : ["None."]),
    "",
  ];
  return [
    `# ${header}`,
    "",
    "| Case | Raised of expected | Raised of blind | Raised of should-fix | Severity agreed | False alarms | Unlabeled per run |",
    "|---|---|---|---|---|---|---|",
    ...scores.map((s) => row(s.id, s, s.runs)),
    row("**Total**", totals, runsTotal),
    "",
    `Cost: $${totals.costUsd.toFixed(2)}. Judge quotes not found in their report: ${totals.unverifiedQuotes}.`,
    "",
    ...section("Expected items not raised in every run", missed),
    ...section("False alarms", alarms),
    ...section("Unlabeled items, for a ruling", extras),
  ].join("\n");
}

// ---------------------------------------------------------------------------------------------------------------
// Main

async function main() {
  const { values } = parseArgs({
    options: {
      case: { type: "string", multiple: true },
      set: { type: "string" },
      runs: { type: "string", default: "1" },
      model: { type: "string" },
      "judge-model": { type: "string" },
      out: { type: "string" },
      lint: { type: "boolean", default: false },
      "dry-run": { type: "boolean", default: false },
      baseline: { type: "boolean", default: false },
      keep: { type: "boolean", default: false },
    },
  });

  const skillText = fs.readFileSync(SKILL_PATH, "utf8");
  const allCases = loadCases();
  const problems = lint(allCases, skillText);
  if (problems.length > 0) {
    console.error(problems.join("\n"));
    process.exit(1);
  }
  if (values.lint) {
    console.log(coverage(allCases, skillText));
    return;
  }

  const wanted = values.case ?? [];
  const unknown = wanted.filter((id) => !allCases.some((c) => c.id === id));
  if (unknown.length > 0) {
    throw new Error(`no such case: ${unknown.join(", ")}`);
  }
  const cases = allCases.filter(
    (c) =>
      (wanted.length === 0 || wanted.includes(c.id)) &&
      (!values.set || c.set === values.set),
  );
  const runs = Number(values.runs);
  if (!Number.isInteger(runs) || runs < 1) {
    throw new Error("--runs must be a positive whole number");
  }

  const repo = sh(["git", "rev-parse", "--show-toplevel"], EVALS_DIR).trim();
  const stamp = new Date().toISOString().replace(/[:.]/g, "-");
  const outDir = path.resolve(
    values.out ?? path.join(os.tmpdir(), "design-review-evals", stamp),
  );
  fs.mkdirSync(outDir, { recursive: true });
  const judgeDir = path.join(outDir, "judge");
  fs.mkdirSync(judgeDir, { recursive: true });
  const skillHash = crypto
    .createHash("sha256")
    .update(skillText)
    .digest("hex")
    .slice(0, 12);

  const all = new Map<string, RunResult[]>();
  for (const c of cases) {
    console.error(`${c.id}: preparing`);
    const prepared = await prepare(c, outDir, repo, values.baseline);
    try {
      const caseDir = path.join(outDir, c.id);
      fs.mkdirSync(caseDir, { recursive: true });
      fs.writeFileSync(path.join(caseDir, "prompt.md"), prepared.prompt);
      if (values["dry-run"]) {
        console.log(
          `${c.id}: ${prepared.inputs.join(", ") || "no input files"}`,
        );
        continue;
      }
      const results: RunResult[] = [];
      for (let run = 1; run <= runs; run++) {
        console.error(`${c.id}: review ${run} of ${runs}`);
        const reviewArgs = [
          "--tools",
          "Read,Grep,Glob",
          ...(values.model ? ["--model", values.model] : []),
        ];
        const review = await claude(
          prepared.prompt,
          reviewArgs,
          prepared.worktree,
          REVIEW_TIMEOUT_MS,
        );
        fs.writeFileSync(
          path.join(caseDir, `run-${run}.report.md`),
          review.text,
        );
        console.error(`${c.id}: judging run ${run}`);
        const judged = await judge(
          c,
          review.text,
          values["judge-model"],
          judgeDir,
        );
        fs.writeFileSync(
          path.join(caseDir, `run-${run}.judge.json`),
          JSON.stringify(judged.judgment, null, 2),
        );
        results.push({
          run,
          costUsd: review.costUsd + judged.costUsd,
          judgment: judged.judgment,
          unverifiedQuotes: judged.unverifiedQuotes,
        });
      }
      all.set(c.id, results);
    } finally {
      if (!values.keep) {
        Bun.spawnSync({
          cmd: ["git", "worktree", "remove", "--force", prepared.worktree],
          cwd: repo,
        });
      }
    }
  }
  if (values["dry-run"]) {
    console.log(`Prompts are in ${outDir}`);
    return;
  }

  const mode = values.baseline ? "no skill" : `skill ${skillHash}`;
  const header = `design-review evals: ${mode}, ${runs} run${runs === 1 ? "" : "s"} per case`;
  const summary = summarize(cases, all, header);
  fs.writeFileSync(path.join(outDir, "summary.md"), summary);
  fs.writeFileSync(
    path.join(outDir, "results.json"),
    JSON.stringify(Object.fromEntries(all), null, 2),
  );
  console.log(summary);
  console.log(`\nReports and judgments are in ${outDir}`);
}

await main();
