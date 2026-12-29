import Fuse from "fuse.js";

type MatchOptions = {
  /** Also match abbreviations and typos. */
  isFuzzy?: boolean;
};

const MATCH_RANK = {
  exact: 0,
  prefix: 1,
  wordPrefix: 2,
  substring: 3,
  abbreviation: 4,
  typo: 5,
} as const;

const MIN_ABBREVIATION_LENGTH = 2;
const MIN_TYPO_LENGTH = 3;
const MAX_TYPO_THRESHOLD = 0.4;
const MAX_TYPO_ERRORS = 3;

const WORD = /[\p{L}\p{N}]+/gu;

type Word = { text: string; start: number };

const normalize = (text: string) => text.trim().toLowerCase();

const getWords = (label: string): Word[] =>
  Array.from(label.matchAll(WORD), (match) => ({
    text: match[0],
    start: match.index,
  }));

// How many letters from the start of the query appear in the word, in the
// same order: 2 for "ltv" and "lifetime" ("l", then "t").
const countLettersInOrder = (
  query: readonly string[],
  word: readonly string[],
) =>
  word.reduce(
    (count, letter) => (query[count] === letter ? count + 1 : count),
    0,
  );

// Whether the query is made of letters from each word, in order. Each word
// gives its first letter and may give more: "ltv" is "Lifetime Value" ("lt"
// from "lifetime", "v" from "value"), "pid" is "Product ID".
const isAbbreviationOf = (
  query: readonly string[],
  words: readonly (readonly string[])[],
): boolean => {
  if (words.length === 0) {
    return query.length === 0;
  }
  const [word, ...otherWords] = words;
  if (query[0] !== word[0]) {
    return false;
  }
  const maxLength = 1 + countLettersInOrder(query.slice(1), word.slice(1));
  return Array.from({ length: maxLength }, (_, index) => index + 1).some(
    (length) => isAbbreviationOf(query.slice(length), otherWords),
  );
};

// A label of one word has no abbreviation.
const isAbbreviation = (query: string, words: readonly Word[]) =>
  words.length > 1 &&
  isAbbreviationOf(
    Array.from(query),
    words.map(({ text }) => Array.from(text)),
  );

const getRank = (
  query: string,
  text: string,
  { isFuzzy = false }: MatchOptions,
) => {
  const label = normalize(text);
  const words = getWords(label);
  if (label === query) {
    return MATCH_RANK.exact;
  }
  if (label.startsWith(query)) {
    return MATCH_RANK.prefix;
  }
  if (words.some(({ start }) => label.startsWith(query, start))) {
    return MATCH_RANK.wordPrefix;
  }
  if (label.includes(query)) {
    return MATCH_RANK.substring;
  }
  if (!isFuzzy) {
    return null;
  }
  const letters = query.replace(/\s+/g, "");
  if (
    letters.length >= MIN_ABBREVIATION_LENGTH &&
    isAbbreviation(letters, words)
  ) {
    return MATCH_RANK.abbreviation;
  }
  return null;
};

// Every group of `wordCount` words that follow each other in the label. For
// "product created at" and 2 words: "product created" and "created at".
const getPhrases = (label: string, wordCount: number) => {
  const words = getWords(label).map(({ text }) => text);
  return words
    .slice(0, Math.max(words.length - wordCount + 1, 0))
    .map((_, index) => words.slice(index, index + wordCount).join(" "));
};

// The items whose terms contain the query with a typo, as a map from item
// index to Fuse score (0 is the best). Fuse scores a typo worse the further
// it is from the start of the text, so it also searches the phrases of each
// term that have as many words as the query: "emial" finds "Customer Email"
// through its phrase "email".
const findTypos = (
  query: string,
  termLists: readonly (readonly string[])[],
) => {
  const queryWordCount = getWords(query).length;
  const documents = termLists.map((terms) => ({
    terms,
    phrases: terms.flatMap((term) =>
      getPhrases(normalize(term), queryWordCount),
    ),
  }));
  const fuse = new Fuse(documents, {
    keys: ["terms", "phrases"],
    includeScore: true,
    // Fuse counts errors as a share of the query, which lets a long query
    // match a label with a different word.
    threshold: Math.min(MAX_TYPO_THRESHOLD, MAX_TYPO_ERRORS / query.length),
  });
  return new Map(
    fuse.search(query).map(({ refIndex, score = 0 }) => [refIndex, score]),
  );
};

/**
 * The items that match the query, best match first: the exact label, then a
 * label prefix, a word prefix, any other part of the label, and with
 * `isFuzzy` an abbreviation and then a typo, closest typo first. Each item is
 * ranked by its best term. Items of the same rank keep their order. An empty query keeps all
 * items.
 */
export const findMatches = <T>(
  items: readonly T[],
  getTerms: (item: T) => readonly string[],
  query: string,
  options: MatchOptions = {},
): T[] => {
  const search = normalize(query);
  if (search === "") {
    return [...items];
  }
  const termLists = items.map(getTerms);
  const typos =
    options.isFuzzy && search.length >= MIN_TYPO_LENGTH
      ? findTypos(search, termLists)
      : new Map<number, number>();
  return items
    .flatMap((item, index) => {
      const ranks = termLists[index]
        .map((term) => getRank(search, term, options))
        .filter((rank) => rank !== null);
      if (ranks.length > 0) {
        return [{ item, rank: Math.min(...ranks) }];
      }
      const typoScore = typos.get(index);
      return typoScore !== undefined
        ? [{ item, rank: MATCH_RANK.typo + typoScore }]
        : [];
    })
    .sort((a, b) => a.rank - b.rank)
    .map(({ item }) => item);
};

export const findExact = <T>(
  items: readonly T[],
  getLabel: (item: T) => string,
  query: string,
) => {
  const search = normalize(query);
  const labels = items.map((item) => getLabel(item).toLowerCase());
  const matches = items.filter((_, index) => labels[index] === search);
  const isPrefixOfOther = labels.some(
    (label) => label !== search && label.startsWith(search),
  );
  const isUnique = matches.length === 1;
  return search !== "" && isUnique && !isPrefixOfOther ? matches[0] : null;
};
