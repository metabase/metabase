import { type BarItem, DRAFT_PREFIX } from "./TokenBar";

/**
 * Prototype: a fake LLM for the bars, as in the filter bar's AI requests. A
 * hidden "?" at the start of the input, or Ask AI, turns the text into a
 * request; the "answer" is the options whose names match its words.
 */
export const AI_PREFIX = "?";
export const ASK_AI_ID = "ai:ask";
export const FAKE_AI_DELAY_MS = 1200;

const STOP_WORDS = new Set([
  "the",
  "and",
  "for",
  "with",
  "from",
  "that",
  "are",
  "only",
  "all",
  "who",
  "which",
  "where",
  "than",
  "more",
  "less",
  "over",
  "per",
]);

export const promptWords = (prompt: string) =>
  prompt
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter((word) => word.length >= 3 && !STOP_WORDS.has(word))
    // "orders" finds "Order", "categories" finds "Category".
    .map((word) =>
      word.replace(/(ies|es|s)$/, (end) => (end === "ies" ? "y" : "")),
    );

const isAnswer = (item: BarItem) =>
  !item.disabled &&
  !item.isAction &&
  !item.id.startsWith("logic:") &&
  !item.id.startsWith("hint:") &&
  item.id !== ASK_AI_ID;

/** The option whose texts share the most words with the request. */
export function bestMatch(items: BarItem[], words: string[]) {
  let best: BarItem | undefined;
  let bestScore = 0;
  for (const item of items.filter(isAnswer)) {
    const texts = [item.label, item.description, ...(item.aliases ?? [])]
      .filter((text) => text != null)
      .join(" ")
      .toLowerCase();
    const score = words.filter((word) => texts.includes(word)).length;
    if (score > bestScore) {
      best = item;
      bestScore = score;
    }
  }
  return best;
}

/** Follows column and operator drafts to a whole condition, preferring the request's words. */
function resolve(
  getItems: (query: string) => BarItem[],
  query: string,
  words: string[],
  depth = 0,
): string | undefined {
  const items = getItems(query).filter(isAnswer);
  const item = bestMatch(items, words) ?? items[0];
  if (item == null) {
    return undefined;
  }
  if (item.id.startsWith(DRAFT_PREFIX)) {
    const next = item.id.slice(DRAFT_PREFIX.length);
    return depth < 3 && next !== query
      ? resolve(getItems, next, words, depth + 1)
      : undefined;
  }
  return item.id;
}

/** Fake answer for a filter bar: one condition per column the request names. */
export function fakeConditions(
  prompt: string,
  getItems: (query: string) => BarItem[],
) {
  const words = promptWords(prompt);
  const columns = [
    ...new Set(
      words.flatMap((word) =>
        getItems(word)
          .filter((item) => item.id.startsWith(DRAFT_PREFIX))
          .slice(0, 1)
          .map((item) => item.id.slice(DRAFT_PREFIX.length)),
      ),
    ),
  ];
  const conditions = (columns.length > 0 ? columns : [""])
    .map((column) => resolve(getItems, column, words))
    .filter((condition) => condition != null);
  return [...new Set(conditions)];
}

const OP_WORDS: [RegExp, "+" | "−" | "×" | "÷"][] = [
  [/\s+(?:minus|less|-|−)\s+/i, "−"],
  [/\s+(?:plus|\+)\s+/i, "+"],
  [/\s+(?:divided by|per|over|\/|÷)\s+/i, "÷"],
  [/\s+(?:times|\*|×)\s+/i, "×"],
];

/** Splits "Revenue minus Cost" into its parts and the operators between them. */
export function splitByOperators(prompt: string) {
  const parts: string[] = [];
  const ops: ("+" | "−" | "×" | "÷")[] = [];
  let rest = prompt;
  for (;;) {
    const found = OP_WORDS.map(([regex, op]) => ({
      match: regex.exec(rest),
      op,
    }))
      .filter(({ match }) => match != null)
      .sort((a, b) => (a.match?.index ?? 0) - (b.match?.index ?? 0))[0];
    if (found?.match == null) {
      parts.push(rest);
      return { parts, ops };
    }
    parts.push(rest.slice(0, found.match.index));
    ops.push(found.op);
    rest = rest.slice(found.match.index + found.match[0].length);
  }
}
