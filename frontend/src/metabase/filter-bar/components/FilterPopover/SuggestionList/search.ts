export type MatchOptions = {
  /** Also match abbreviations and typos; only for queries long enough. */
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

type MatchRank = (typeof MATCH_RANK)[keyof typeof MATCH_RANK];

const MIN_ABBREVIATION_LENGTH = 2;
const MIN_TYPO_LENGTH = 3;
const MIN_TWO_TYPOS_LENGTH = 8;

const WORD = /[\p{L}\p{N}]+/gu;

const normalize = (text: string) => text.trim().toLowerCase();

const getWords = (text: string) => Array.from(text.matchAll(WORD));

const getWordStarts = (text: string) =>
  getWords(text).map((word) => word.index);

// The query positions where the word can end when it gives its first letter
// and then any of its other letters in order.
const getWordEnds = (query: string, word: string, start: number) =>
  query[start] === word[0]
    ? Array.from(word.slice(1)).reduce(
        (ends, char) => {
          const last = ends[ends.length - 1];
          return query[last] === char ? [...ends, last + 1] : ends;
        },
        [start + 1],
      )
    : [];

// Each word gives its first letter and then any of its other letters in
// order: "ltv" is "LifeTime Value", "pid" is "Product ID".
const isAbbreviation = (query: string, text: string) => {
  const words = getWords(text).map(([word]) => word);
  const ends = words.reduce(
    (starts, word) => [
      ...new Set(starts.flatMap((start) => getWordEnds(query, word, start))),
    ],
    [0],
  );
  return words.length > 1 && ends.includes(query.length);
};

// Edit distance where a swap of two neighboring letters counts as one edit.
const getEditDistance = (a: string, b: string) => {
  const rows = Array.from({ length: a.length + 1 }, (_, i) =>
    Array.from({ length: b.length + 1 }, (_, j) => (i === 0 ? j : i)),
  );
  for (let i = 1; i <= a.length; i++) {
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      rows[i][j] = Math.min(
        rows[i - 1][j] + 1,
        rows[i][j - 1] + 1,
        rows[i - 1][j - 1] + cost,
      );
      if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) {
        rows[i][j] = Math.min(rows[i][j], rows[i - 2][j - 2] + 1);
      }
    }
  }
  return rows[a.length][b.length];
};

// The query, with a typo or two, is the start of a word of the text.
const hasTypoMatch = (text: string, query: string) => {
  const maxEdits = query.length < MIN_TWO_TYPOS_LENGTH ? 1 : 2;
  return getWordStarts(text).some((start) => {
    const rest = text.slice(start);
    const lengths = [query.length - 1, query.length, query.length + 1];
    return lengths.some(
      (length) =>
        length <= rest.length &&
        getEditDistance(query, rest.slice(0, length)) <= maxEdits,
    );
  });
};

const getRank = (
  text: string,
  query: string,
  { isFuzzy = false }: MatchOptions,
): MatchRank | null => {
  const label = normalize(text);
  if (label === query) {
    return MATCH_RANK.exact;
  }
  if (label.startsWith(query)) {
    return MATCH_RANK.prefix;
  }
  if (getWordStarts(label).some((start) => label.startsWith(query, start))) {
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
    isAbbreviation(letters, label)
  ) {
    return MATCH_RANK.abbreviation;
  }
  if (query.length >= MIN_TYPO_LENGTH && hasTypoMatch(label, query)) {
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
        .map((term) => getRank(term, search, options))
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
  const search = query.trim().toLowerCase();
  const labels = items.map((item) => getLabel(item).toLowerCase());
  const matches = items.filter((_, index) => labels[index] === search);
  const isPrefixOfOther = labels.some(
    (label) => label !== search && label.startsWith(search),
  );
  const isUnique = matches.length === 1;
  return search !== "" && isUnique && !isPrefixOfOther ? matches[0] : null;
};
