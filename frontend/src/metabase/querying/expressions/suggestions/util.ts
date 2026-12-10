import { snippetCompletion } from "@codemirror/autocomplete";
import Fuse from "fuse.js";

import type * as Lib from "metabase-lib";

import { getDisplayNameWithSeparator } from "../identifier";
import { tokenAtPos } from "../position";
import {
  CALL,
  FIELD,
  IDENTIFIER,
  LOGICAL_AND,
  LOGICAL_NOT,
  LOGICAL_OR,
  type Token,
} from "../pratt";

import { withPlaceholders } from "./placeholders";
import { signatureSnippet } from "./signature";
import type { ExpressionSuggestion } from "./types";

export function expressionClauseCompletion(
  clause: Lib.MBQLClauseFunctionConfig,
  {
    type,
    matches,
    hasPlaceholders = false,
  }: {
    type: string;
    matches?: [number, number][];
    /** Inserts the required arguments as placeholders, with a stop after the call. */
    hasPlaceholders?: boolean;
  },
): ExpressionSuggestion {
  const options = {
    type,
    label: clause.displayName,
    displayLabel: clause.displayName,
  };
  if (!hasPlaceholders) {
    const completion = snippetCompletion(
      expressionClauseSnippet(clause),
      options,
    );
    return { ...completion, icon: "function", matches };
  }
  const template = signatureSnippet(clause);
  const completion = withPlaceholders(
    snippetCompletion(template, options),
    template,
  );
  return { ...completion, icon: "function", clauseName: clause.name, matches };
}

export function expressionClauseSnippet(clause: Lib.MBQLClauseFunctionConfig) {
  const args =
    clause.args
      .filter((arg) => arg.name !== "…")
      .map((arg) => "${" + (arg.template ?? arg.name) + "}")
      .join(", ") ?? "";

  return `${clause.displayName}(${args})`;
}

export function referenceTokenMatcher(options: { displayLabel: string }[]) {
  const names = options.map(({ displayLabel }) =>
    getDisplayNameWithSeparator(displayLabel, " ").toLowerCase(),
  );
  function matchesName(text: string) {
    const prefix = getDisplayNameWithSeparator(text, " ").toLowerCase();
    return names.some(
      (name) => name.startsWith(prefix) || name.includes(` ${prefix}`),
    );
  }
  return (source: string, pos: number) => tokenAtPos(source, pos, matchesName);
}

export function fuzzyMatcher(options: ExpressionSuggestion[]) {
  const fuse = new Fuse(options, {
    keys: ["displayLabel"],
    includeScore: true,
    includeMatches: true,
  });

  return function (word: string) {
    return fuse
      .search(word)
      .sort((a, b) => (a.score ?? 0) - (b.score ?? 0))
      .map((result) => {
        result.item.matches =
          result.matches?.flatMap((match) => match.indices) ?? [];
        return result.item;
      });
  };
}

export function isIdentifier(token: Token | null) {
  return token != null && (token.type === IDENTIFIER || token.type === CALL);
}

const PREFIX_OPERATORS = new Set([LOGICAL_OR, LOGICAL_AND, LOGICAL_NOT]);

export function isPotentialFunctionPrefix(token: Token) {
  return isIdentifier(token) || PREFIX_OPERATORS.has(token.type);
}

export function isFieldReference(token: Token | null) {
  return token != null && token.type === FIELD;
}

/**
 * The words of a label in lower case, with camelCase split: "datetimeAdd" gives "datetime" and
 * "add".
 */
function getWords(label: string) {
  return label
    .replace(/(\p{Ll})(\p{Lu})/gu, "$1 $2")
    .toLowerCase()
    .split(/[^\p{L}\p{N}]+/u)
    .filter((labelWord) => labelWord.length > 0);
}

/**
 * True when the label has the letters of the word in order. A one-letter word only matches the
 * start of a word of the label, like "a" in "Created At" or in "datetimeAdd".
 */
export function hasLettersInOrder(label: string, word: string) {
  const text = label.toLowerCase();
  if (word.length === 1) {
    return getWords(label).some((labelWord) =>
      labelWord.startsWith(word.toLowerCase()),
    );
  }
  let position = 0;
  for (const letter of word.toLowerCase()) {
    position = text.indexOf(letter, position) + 1;
    if (position === 0) {
      return false;
    }
  }
  return true;
}
