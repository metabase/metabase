import {
  type CompletionContext,
  completionStatus,
  startCompletion,
} from "@codemirror/autocomplete";
import type { EditorState } from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { t } from "ttag";

import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getSupportedClauses } from "../clause";

import type { CompletionResult } from "./types";
import { expressionClauseCompletion } from "./util";

/** Functions to suggest before the user types anything, most useful first. */
export const COMMON_FUNCTIONS: readonly Lib.DefinedClauseName[] = [
  "case",
  "coalesce",
  "datetime-diff",
  "concat",
  "round",
];

type Options = {
  expressionMode: Lib.ExpressionMode;
  database: Pick<Database, "features"> | undefined;
};

/** Suggests the common functions that the database supports while the expression is empty. */
export function suggestCommonFunctions({ expressionMode, database }: Options) {
  const supported = getSupportedClauses({ expressionMode, database });
  const options = COMMON_FUNCTIONS.flatMap((name) => {
    const clause = supported.find((clause) => clause.name === name);
    return clause != null
      ? [
          expressionClauseCompletion(clause, {
            type: "function",
            hasPlaceholders: true,
          }),
        ]
      : [];
  });
  if (options.length === 0) {
    return null;
  }
  options[0] = { ...options[0], heading: t`Suggested` };

  return function (context: CompletionContext): CompletionResult | null {
    if (!isEmpty(context.state)) {
      return null;
    }
    return { from: context.pos, to: context.pos, options, filter: false };
  };
}

function isEmpty(state: EditorState) {
  return state.doc.toString().trim() === "";
}

/**
 * Opens the suggestions in a focused, empty editor, so that the common functions show without
 * typing. The editor can get focus while it's still read-only, as it formats the expression it
 * opened with, so the suggestions also open when that ends.
 */
export function openWhenEmpty() {
  return EditorView.updateListener.of((update) => {
    const { view, state } = update;
    const canOpen = (state: EditorState) =>
      view.hasFocus && isEmpty(state) && completionStatus(state) == null;
    const mayOpen =
      update.docChanged ||
      update.focusChanged ||
      update.startState.readOnly !== state.readOnly ||
      update.transactions.some((transaction) => transaction.reconfigured);
    if (mayOpen && canOpen(state)) {
      setTimeout(() => {
        if (canOpen(view.state)) {
          startCompletion(view);
        }
      });
    }
  });
}
