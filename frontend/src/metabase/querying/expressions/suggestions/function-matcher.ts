import _ from "underscore";

import { isEmpty } from "metabase/utils/validate";

import { getClauseDefinition } from "../clause";

import type { ExpressionSuggestion } from "./types";
import { fuzzyMatcher, hasLettersInOrder } from "./util";

const MIN_ALIAS_PREFIX_LENGTH = 3;

function getAliases(option: ExpressionSuggestion) {
  return !isEmpty(option.clauseName)
    ? getClauseDefinition(option.clauseName).aliases
    : [];
}

function getLabel(option: ExpressionSuggestion) {
  return (option.displayLabel ?? option.label).toLowerCase();
}

/**
 * Matches functions by their name, with the letters of the word in order, and by their aliases.
 * The order is: names that start with the word, aliases equal to it, other name matches, then
 * aliases that start with it.
 *
 * An alias match carries the alias, because the label doesn't show why it matches.
 */
export function functionMatcher(options: ExpressionSuggestion[]) {
  const matchNames = fuzzyMatcher(options);

  return function (word: string): ExpressionSuggestion[] {
    const text = word.trim().toLowerCase();
    const byName = matchNames(word);
    const [byNamePrefix, byOtherName] = _.partition(
      byName.filter((option) => hasLettersInOrder(option.label, text)),
      (option) => getLabel(option).startsWith(text),
    );
    const byAlias = (isMatch: (alias: string) => boolean) =>
      options.flatMap((option) => {
        const alias = getAliases(option).find(isMatch);
        return !isEmpty(alias)
          ? [{ ...option, matches: undefined, matchedAlias: alias }]
          : [];
      });
    const byAliasPrefix =
      text.length >= MIN_ALIAS_PREFIX_LENGTH
        ? byAlias((alias) => alias.startsWith(text))
        : [];

    return _.uniq(
      [
        ...byNamePrefix,
        ...byAlias((alias) => alias === text),
        ...byOtherName,
        ...byAliasPrefix,
      ],
      false,
      (option) => option.label,
    );
  };
}

/**
 * Matches the options of functions or aggregations. With code assistance, they also match by
 * alias, so the result skips CodeMirror's own filter, which would drop the alias matches.
 */
export function clauseMatcher(
  options: ExpressionSuggestion[],
  hasCodeAssistance: boolean,
) {
  const match = hasCodeAssistance
    ? functionMatcher(options)
    : fuzzyMatcher(options);
  const toResult = <T extends object>(result: T) =>
    hasCodeAssistance ? { ...result, filter: false } : result;
  return { match, toResult };
}
