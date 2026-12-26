import {
  type CompletionContext,
  completionStatus,
  startCompletion,
} from "@codemirror/autocomplete";
import type { EditorState } from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { t } from "ttag";

import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getSupportedClauses } from "../clause";

import type { CompletionResult } from "./types";
import { expressionClauseCompletion } from "./util";

/** Most useful first. */
export const COMMON_FUNCTIONS: Record<
  Lib.ExpressionMode,
  readonly Lib.DefinedClauseName[]
> = {
  expression: ["case", "coalesce", "datetime-diff", "concat", "round"],
  filter: ["contains", "in", "time-interval", "is-null", "between"],
  aggregation: ["count", "sum", "count-where", "distinct", "share"],
};

type Options = {
  expressionMode: Lib.ExpressionMode;
  database: Pick<Database, "features"> | undefined;
};

export function suggestCommonFunctions({ expressionMode, database }: Options) {
  const supported = getSupportedClauses({ expressionMode, database });
  const options = COMMON_FUNCTIONS[expressionMode].flatMap((name) => {
    const clause = supported.find((clause) => clause.name === name);
    return !isEmpty(clause)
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
    if (!isEmptyDocument(context.state)) {
      return null;
    }
    return { from: context.pos, to: context.pos, options, filter: false };
  };
}

function isEmptyDocument(state: EditorState) {
  return state.doc.toString().trim() === "";
}

export function openWhenEmpty() {
  return EditorView.updateListener.of((update) => {
    const { view, state } = update;
    const canOpen = (state: EditorState) =>
      view.hasFocus &&
      isEmptyDocument(state) &&
      isEmpty(completionStatus(state));
    const mayOpen =
      update.docChanged ||
      update.focusChanged ||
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
