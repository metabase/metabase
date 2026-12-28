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

// The query position after the word when the word gives its first letter
// and then as many of its other letters, in order, as it can. Any position
// between `start + 1` and this one can follow the word as well.
const getLastWordEnd = (
  query: readonly string[],
  word: readonly string[],
  start: number,
) => {
  if (query[start] !== word[0]) {
    return null;
  }
  let end = start + 1;
  for (const letter of word.slice(1)) {
    if (query[end] === letter) {
      end++;
    }
  }
  return end;
};

// The label has 2 words or more, and each word, in order, gives its first
// letter and then any of its other letters, in order: "ltv" is "Lifetime
// Value" (l and t from "lifetime", v from "value"), "pid" is "Product ID".
const isAbbreviation = (query: string, words: readonly Word[]) => {
  const queryLetters = Array.from(query);
  const ends = words.reduce(
    (starts, word) => {
      const wordLetters = Array.from(word.text);
      const nextStarts = new Set<number>();
      starts.forEach((start) => {
        const lastEnd = getLastWordEnd(queryLetters, wordLetters, start);
        for (let end = start + 1; lastEnd !== null && end <= lastEnd; end++) {
          nextStarts.add(end);
        }
      });
      return nextStarts;
    },
    new Set([0]),
  );
  return words.length > 1 && ends.has(queryLetters.length);
};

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

// The runs of `length` words in a row of the label: "created at" in
// "Product Created At" for a query of 2 words.
const getPhrases = (label: string, length: number) => {
  const words = getWords(label).map(({ text }) => text);
  return words
    .slice(0, Math.max(words.length - length + 1, 0))
    .map((_, index) => words.slice(index, index + length).join(" "));
};

// The scores, from 0 for the best, of the items whose label has the query
// with a typo, by item index. Fuse
// scores a typo worse the further it is from the start of the text, so it
// searches each run of as many words as the query has on its own too.
const findTypos = (
  query: string,
  termLists: readonly (readonly string[])[],
) => {
  const queryLength = getWords(query).length;
  const documents = termLists.map((terms) => ({
    terms,
    phrases: terms.flatMap((term) => getPhrases(normalize(term), queryLength)),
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
