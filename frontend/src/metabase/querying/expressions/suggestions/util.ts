import { snippetCompletion } from "@codemirror/autocomplete";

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

import { FUNCTION_ALIASES } from "./aliases";
import { withPlaceholders } from "./placeholders";
import { matchOptions } from "./text-match";
import type { ExpressionSuggestion } from "./types";

export function expressionClauseCompletion(
  clause: Lib.MBQLClauseFunctionConfig,
  {
    type,
    matches,
  }: {
    type: string;
    matches?: [number, number][];
  },
): ExpressionSuggestion {
  const template = expressionClauseSnippet(clause);
  const completion = withPlaceholders(
    snippetCompletion(template, {
      type,
      label: clause.displayName,
      displayLabel: clause.displayName,
    }),
    template,
  );
  return {
    ...completion,
    icon: "function",
    clauseName: clause.name,
    matches,
    aliases: FUNCTION_ALIASES[clause.name],
  };
}

/**
 * A function with a placeholder for each value it needs, like
 * `datetimeDiff(${datetime1}, ${datetime2}, ${unit})${}`. Optional values are
 * left out; a comma after the last value adds them. The empty stop at the end
 * is where Tab goes after the last value, after the parentheses.
 */
export function expressionClauseSnippet(clause: Lib.MBQLClauseFunctionConfig) {
  const args = clause.args
    .filter((arg) => arg.name !== "…" && !arg.optional)
    .map((arg) => "${" + (arg.template ?? arg.name) + "}");

  const call = `${clause.displayName}(${args.join(", ")})`;
  return args.length > 0 ? `${call}\${}` : call;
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
  return function (word: string) {
    return matchOptions(options, word);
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
