import type { CompletionContext } from "@codemirror/autocomplete";

import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getSupportedClauses } from "../clause";
import { tokenAtPos } from "../position";
import { GROUP } from "../pratt";

import { functionMatcher } from "./function-matcher";
import {
  expressionClauseCompletion,
  fuzzyMatcher,
  isFieldReference,
  isPotentialFunctionPrefix,
} from "./util";

export type Options = {
  expressionMode: Lib.ExpressionMode;
  database: Pick<Database, "features"> | undefined;
  hasCodeAssistance?: boolean;
};

export function suggestFunctions({
  expressionMode,
  database,
  hasCodeAssistance = false,
}: Options) {
  if (expressionMode !== "expression" && expressionMode !== "filter") {
    return null;
  }

  const functions = getSupportedClauses({ expressionMode, database }).map(
    (func) =>
      expressionClauseCompletion(func, {
        type: "function",
        hasPlaceholders: hasCodeAssistance,
      }),
  );

  const matcher = hasCodeAssistance
    ? functionMatcher(functions)
    : fuzzyMatcher(functions);

  return function (context: CompletionContext) {
    const source = context.state.doc.toString();
    const token = tokenAtPos(source, context.pos);

    if (
      !token ||
      !isPotentialFunctionPrefix(token) ||
      isFieldReference(token)
    ) {
      return null;
    }

    // do not expand template if the next token is a (
    const next = tokenAtPos(source, token.end + 1);
    const options = matcher(token.text).map((option) => ({
      ...option,
      apply: next?.type === GROUP ? undefined : option.apply,
    }));

    const result = { from: token.start, to: token.end, options };
    // Aliases match words that CodeMirror's own filter would drop.
    return hasCodeAssistance ? { ...result, filter: false } : result;
  };
}
