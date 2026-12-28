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
const MIN_TWO_TYPOS_LENGTH = 8;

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

// Whether the text begins with the query with up to `maxEdits` edits: an
// added, missing or changed letter, or two neighboring letters swapped. The
// part of the text that matches has `MIN_TYPO_LENGTH` letters or more.
const startsWithTypo = (query: string, text: string, maxEdits: number) => {
  const width = Math.min(text.length, query.length + maxEdits);
  let previousRow: number[] = [];
  let row = Array.from({ length: width + 1 }, (_, j) => j);
  for (let i = 1; i <= query.length; i++) {
    const nextRow = [i];
    for (let j = 1; j <= width; j++) {
      const cost = query[i - 1] === text[j - 1] ? 0 : 1;
      const isSwap =
        i > 1 &&
        j > 1 &&
        query[i - 1] === text[j - 2] &&
        query[i - 2] === text[j - 1];
      nextRow[j] = Math.min(
        row[j] + 1,
        nextRow[j - 1] + 1,
        row[j - 1] + cost,
        isSwap ? previousRow[j - 2] + 1 : Infinity,
      );
    }
    // No later row can get back under the limit.
    if (Math.min(...nextRow) > maxEdits) {
      return false;
    }
    previousRow = row;
    row = nextRow;
  }
  return row.some(
    (edits, length) => length >= MIN_TYPO_LENGTH && edits <= maxEdits,
  );
};

// The label, from the start of one of its words on, begins with the query
// with 1 edit, or 2 for a query of `MIN_TWO_TYPOS_LENGTH` letters or more.
const hasTypo = (query: string, label: string, words: readonly Word[]) => {
  const maxEdits = query.length < MIN_TWO_TYPOS_LENGTH ? 1 : 2;
  return words.some(({ start }) =>
    startsWithTypo(query, label.slice(start), maxEdits),
  );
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
  if (query.length >= MIN_TYPO_LENGTH && hasTypo(query, label, words)) {
    return MATCH_RANK.typo;
  }
  return null;
};

/**
 * The items that match the query, best match first: the exact label, then a
 * label prefix, a word prefix, any other part of the label, and with
 * `isFuzzy` an abbreviation and then a typo. Each item is ranked by its best
 * term. Items of the same rank keep their order. An empty query keeps all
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
  return items
    .flatMap((item) => {
      const ranks = getTerms(item)
        .map((term) => getRank(search, term, options))
        .filter((rank) => rank !== null);
      return ranks.length > 0 ? [{ item, rank: Math.min(...ranks) }] : [];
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
