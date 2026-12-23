import { StreamLanguage } from "@codemirror/language";
import { yaml } from "@codemirror/legacy-modes/mode/yaml";
import { highlightCode } from "@lezer/highlight";
import { diffLines } from "diff";

import { metabaseSyntaxHighlighting } from "metabase/ui/syntax";

const CONTEXT_LINES = 3;
const MIN_COLLAPSED_LINES = 4;

const yamlLanguage = StreamLanguage.define(yaml);

export type DiffToken = {
  text: string;
  className: string;
};

export type DiffLine = {
  type: "context" | "added" | "removed";
  beforeNumber: number | null;
  afterNumber: number | null;
  tokens: DiffToken[];
};

export type DiffSection = {
  isCollapsed: boolean;
  lines: DiffLine[];
};

export type SplitRow = {
  before: DiffLine | null;
  after: DiffLine | null;
};

function highlightLines(code: string): DiffToken[][] {
  let line: DiffToken[] = [];
  const lines = [line];
  highlightCode(
    code,
    yamlLanguage.parser.parse(code),
    metabaseSyntaxHighlighting,
    (text, className) => line.push({ text, className }),
    () => {
      line = [];
      lines.push(line);
    },
  );
  return lines;
}

export function getDiffLines(before: string, after: string): DiffLine[] {
  const beforeTokens = highlightLines(before);
  const afterTokens = highlightLines(after);
  const lines: DiffLine[] = [];
  let beforeCount = 0;
  let afterCount = 0;

  diffLines(before, after).forEach(({ added, removed, count = 0 }) => {
    for (let index = 0; index < count; index++) {
      if (removed) {
        lines.push({
          type: "removed",
          beforeNumber: beforeCount + 1,
          afterNumber: null,
          tokens: beforeTokens[beforeCount] ?? [],
        });
        beforeCount++;
      } else {
        lines.push({
          type: added ? "added" : "context",
          beforeNumber: added ? null : beforeCount + 1,
          afterNumber: afterCount + 1,
          tokens: afterTokens[afterCount] ?? [],
        });
        afterCount++;
        if (!added) {
          beforeCount++;
        }
      }
    }
  });

  return lines;
}

/** The lines split where unchanged ones are far enough from any change to be collapsed. */
export function getDiffSections(lines: DiffLine[]): DiffSection[] {
  const sections: DiffSection[] = [];
  let start = 0;

  while (start < lines.length) {
    const isContext = lines[start].type === "context";
    let end = start;
    while (
      end < lines.length &&
      (lines[end].type === "context") === isContext
    ) {
      end++;
    }

    const collapsedStart = start === 0 ? start : start + CONTEXT_LINES;
    const collapsedEnd = end === lines.length ? end : end - CONTEXT_LINES;
    if (isContext && collapsedEnd - collapsedStart >= MIN_COLLAPSED_LINES) {
      sections.push(
        { isCollapsed: false, lines: lines.slice(start, collapsedStart) },
        { isCollapsed: true, lines: lines.slice(collapsedStart, collapsedEnd) },
        { isCollapsed: false, lines: lines.slice(collapsedEnd, end) },
      );
    } else {
      sections.push({ isCollapsed: false, lines: lines.slice(start, end) });
    }
    start = end;
  }

  return sections.filter((section) => section.lines.length > 0);
}

/** The lines as rows of a side by side diff, with removed lines next to the added lines that replace them. */
export function getSplitRows(lines: DiffLine[]): SplitRow[] {
  const rows: SplitRow[] = [];
  let removed: DiffLine[] = [];
  let added: DiffLine[] = [];

  const flush = () => {
    for (
      let index = 0;
      index < Math.max(removed.length, added.length);
      index++
    ) {
      rows.push({
        before: removed[index] ?? null,
        after: added[index] ?? null,
      });
    }
    removed = [];
    added = [];
  };

  lines.forEach((line) => {
    if (line.type === "removed") {
      removed.push(line);
    } else if (line.type === "added") {
      added.push(line);
    } else {
      flush();
      rows.push({ before: line, after: line });
    }
  });
  flush();

  return rows;
}
