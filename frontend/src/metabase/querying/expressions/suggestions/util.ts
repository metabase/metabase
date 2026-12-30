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
  const completion = snippetCompletion(expressionClauseSnippet(clause), {
    type,
    label: clause.displayName,
    displayLabel: clause.displayName,
  });
  return { ...completion, icon: "function", matches };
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
