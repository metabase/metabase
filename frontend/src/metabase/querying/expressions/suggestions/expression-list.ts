import {
  type CompletionContext,
  type CompletionResult,
  closeCompletion,
} from "@codemirror/autocomplete";
import { t } from "ttag";

import type * as Lib from "metabase-lib";

import { enclosingFunction } from "../position";

import type { ExpressionSuggestion } from "./types";

export const EXPRESSION_LIST_COMPLETION_TYPE = "expression-list";

/** After every other group, so the option stays last below its own divider. */
const EXPRESSION_LIST_SECTION = {
  name: EXPRESSION_LIST_COMPLETION_TYPE,
  rank: Number.MAX_SAFE_INTEGER,
};

/** Opens the list of expressions, at the page of the function around the cursor when there is one. */
export type OpenExpressionList = (functionName?: Lib.DefinedClauseName) => void;

/** Adds the "Open list of expressions" option below the options of `complete`, never on its own. */
export function withExpressionListOption(
  complete: (context: CompletionContext) => CompletionResult | null,
  openExpressionList: OpenExpressionList,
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
      closeCompletion(view);
      openExpressionList(fn?.name);
    },
  };

  return (context: CompletionContext): CompletionResult | null => {
    const result = complete(context);
    if (result == null || result.options.length === 0) {
      return result;
    }
    return { ...result, options: [...result.options, option] };
  };
}
