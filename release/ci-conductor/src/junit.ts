// The shared JUnit utilities: discover a producer's JUnit files in a directory
// (`findJunitFiles`) and turn one file's `<testcase>`/`<failure>` document into
// NormalizedTest[] (`parseJunit`). Format-level and producer-agnostic — both
// the backend (hawk) and the frontend (jest-junit) adapters build on these. The
// per-suite parts (which entries are this producer's files, how fields map, the
// suite label) stay in `adapters/`. JUnit XML is simple, machine-generated
// markup, so we parse it ourselves rather than pull in a dependency.

import { readdirSync } from "node:fs";
import { join } from "node:path";

import type { NormalizedTest } from "./contract.ts";

/**
 * List files under `dir` (recursively), keeping those `select` returns, as
 * paths joined to `dir`. Each adapter passes the topical part — which entries
 * are *its* JUnit files (hawk's `*.xml`, jest-junit's configured output
 * name, ...). Returns [] on any IO error — a missing artifact directory is a
 * no-op, not a failure (reporting is best-effort).
 */
export function findJunitFiles(
  dir: string,
  select: (entries: string[]) => string[],
): string[] {
  try {
    const entries = readdirSync(dir, { recursive: true }).map(String);
    return select(entries).map((entry) => join(dir, entry));
  } catch {
    return [];
  }
}

const entities: Record<string, string> = {
  lt: "<",
  gt: ">",
  amp: "&",
  quot: '"',
  apos: "'",
};

// Decode exactly once: &amp;#10; is literal text, not a newline.
function decodeEntities(value: string): string {
  if (!value.includes("&")) {
    return value;
  }
  return value.replace(
    /&(lt|gt|quot|apos|amp|#\d+|#x[\da-fA-F]+);/g,
    (original: string, entity: string) => {
      if (!entity.startsWith("#")) {
        return entities[entity];
      }
      const code = entity.startsWith("#x")
        ? Number.parseInt(entity.slice(2), 16)
        : Number(entity.slice(1));
      return code <= 0x10ffff && !(code >= 0xd800 && code <= 0xdfff)
        ? String.fromCodePoint(code)
        : original;
    },
  );
}

function attributes(source: string): Map<string, string> {
  const result = new Map<string, string>();
  for (const match of source.matchAll(
    /([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g,
  )) {
    result.set(match[1], decodeEntities(match[2] ?? match[3]));
  }
  return result;
}

type Token =
  | { kind: "open"; name: string; attrs: string }
  | { kind: "close"; name: string }
  | { kind: "text"; value: string; literal: boolean };

// Hawk embeds arbitrary assertion output in CDATA. Consume each section as a
// unit before looking for tags, even when it contains a literal </testcase>.
function* tokens(xml: string): Generator<Token> {
  // Quoted attributes can contain '>' (e.g. Clojure's ->).
  const tag = /<(\/?)([\w:.-]+)((?:[^>"'<]|"[^"]*"|'[^']*')*?)(\/?)>/y;
  let pos = 0;
  while (pos < xml.length) {
    const start = xml.indexOf("<", pos);
    if (start < 0) {
      return;
    }
    if (start > pos) {
      yield { kind: "text", value: xml.slice(pos, start), literal: false };
    }
    if (xml.startsWith("<![CDATA[", start)) {
      const end = xml.indexOf("]]>", start + 9);
      if (end < 0) {
        return;
      }
      yield { kind: "text", value: xml.slice(start + 9, end), literal: true };
      pos = end + 3;
      continue;
    }
    if (xml.startsWith("<?", start) || xml.startsWith("<!", start)) {
      const marker = xml.startsWith("<!--", start)
        ? "-->"
        : xml.startsWith("<?", start)
          ? "?>"
          : ">";
      const end = xml.indexOf(marker, start + 2);
      if (end < 0) {
        return;
      }
      pos = end + marker.length;
      continue;
    }
    tag.lastIndex = start;
    const match = tag.exec(xml);
    if (!match) {
      return;
    }
    pos = tag.lastIndex;
    const [, closing, name, attrs, selfClosing] = match;
    if (!closing) {
      yield { kind: "open", name, attrs };
    }
    if (closing || selfClosing) {
      yield { kind: "close", name };
    }
  }
}

type Problem = { message?: string; body: string };

type TestCase = {
  depth: number;
  attrs: string;
  skipped: boolean;
  problems: Problem[];
};

function normalize(
  test: TestCase,
  ignorePassingTests: boolean,
): NormalizedTest | null {
  const { problems, skipped } = test;
  if (!problems.length && (ignorePassingTests || skipped)) {
    return null;
  }
  const attrs = attributes(test.attrs);
  const name = attrs.get("name")?.trim();
  if (!name) {
    return null;
  }
  return {
    name,
    path: attrs.get("classname")?.trim() || undefined,
    file: attrs.get("file")?.trim() || null,
    message: problems.find((problem) => problem.message)?.message ?? null,
    stack:
      problems
        .map((problem) => problem.body.trim())
        .filter(Boolean)
        .join("\n\n") || undefined,
    status: problems.length ? "failure" : "passed",
  };
}

/**
 * Emit completed failing testcases, including failures with only a message
 * attribute. Reruns also need passes to identify recovered flakes. A skipped
 * test is never a confirmed pass.
 */
export function parseJunit(
  xml: string,
  ignorePassingTests: boolean = true,
): NormalizedTest[] {
  const tests: NormalizedTest[] = [];
  const parents: string[] = [];
  let current: TestCase | undefined;
  let problem: Problem | undefined;
  for (const token of tokens(xml)) {
    if (token.kind === "text") {
      if (problem) {
        problem.body += token.literal
          ? token.value
          : decodeEntities(token.value);
      }
      continue;
    }
    const { name } = token;
    if (token.kind === "open") {
      const parent = parents.at(-1);
      parents.push(name);
      if (
        name === "testcase" &&
        !current &&
        (!parent || parent === "testsuite" || parent === "testsuites")
      ) {
        current = {
          depth: parents.length,
          attrs: token.attrs,
          skipped: false,
          problems: [],
        };
      } else if (current && parents.length === current.depth + 1) {
        if (name === "failure" || name === "error") {
          problem = {
            message: attributes(token.attrs).get("message"),
            body: "",
          };
          current.problems.push(problem);
        } else if (name === "skipped") {
          current.skipped = true;
        }
      }
      continue;
    }
    if (parents.pop() !== name) {
      break;
    }
    if (current && parents.length < current.depth) {
      const test = normalize(current, ignorePassingTests);
      if (test) {
        tests.push(test);
      }
      current = undefined;
    }
    if (current && parents.length === current.depth) {
      problem = undefined;
    }
  }
  return tests;
}
