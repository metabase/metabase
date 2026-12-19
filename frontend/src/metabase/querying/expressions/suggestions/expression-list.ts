import {
  type CompletionContext,
  type CompletionResult,
  closeCompletion,
} from "@codemirror/autocomplete";
import { t } from "ttag";

import type * as Lib from "metabase-lib";

import { clausesForMode } from "../clause";
import { enclosingFunction } from "../position";

import type { ExpressionSuggestion } from "./types";

export const EXPRESSION_LIST_COMPLETION_TYPE = "expression-list";

/** After every other group, so the option stays last below its own divider. */
const EXPRESSION_LIST_SECTION = {
  name: EXPRESSION_LIST_COMPLETION_TYPE,
  rank: Number.MAX_SAFE_INTEGER,
};

export type OpenExpressionList = (functionName?: Lib.DefinedClauseName) => void;

/** The option goes after the options of `complete`, and never shows on its own. */
export function withExpressionListOption(
  complete: (context: CompletionContext) => CompletionResult | null,
  openExpressionList: OpenExpressionList,
  expressionMode: Lib.ExpressionMode,
) {
  const option: ExpressionSuggestion = {
    type: EXPRESSION_LIST_COMPLETION_TYPE,
    label: t`Open list of expressions`,
    icon: "reference",
    section: EXPRESSION_LIST_SECTION,
    apply: (view) => {
      const { state } = view;
      const fn = enclosingFunction(
        state.doc.toString(),
        state.selection.main.head,
      );
      const isUsable =
        fn !== null &&
        clausesForMode(expressionMode).some(
          (clause) => clause.name === fn.name,
        );
      closeCompletion(view);
      openExpressionList(isUsable ? fn.name : undefined);
    },
  };

  return (context: CompletionContext): CompletionResult | null => {
    const result = complete(context);
    if (result === null || result.options.length === 0) {
      return result;
    }
    return { ...result, options: [...result.options, option] };
  };
}
