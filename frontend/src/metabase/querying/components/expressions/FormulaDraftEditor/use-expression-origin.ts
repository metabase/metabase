import { invertedEffects, isolateHistory } from "@codemirror/commands";
import {
  EditorState,
  type Extension,
  StateEffect,
  StateField,
  type Transaction,
} from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { useState } from "react";

import type { CustomExpressionOrigin } from "./analytics";

type AiExpression = {
  source: string;
  formula: string | null;
};

/** The AI expression that the text comes from. */
type AiDraft = {
  expression: AiExpression;
  isReplaced: boolean;
  /** How many brackets or quotes the user typed around a selection of all the text. */
  wrapDepth: number;
};

const setAiDraft = /* #__PURE__ */ StateEffect.define<AiDraft | null>();

const aiDraftField = /* #__PURE__ */ StateField.define<AiDraft | null>({
  create: () => null,
  update(value, transaction) {
    for (const effect of transaction.effects) {
      if (effect.is(setAiDraft)) {
        value = effect.value;
      }
    }
    return value;
  },
});

/** Undo and redo bring back the AI draft together with its text. */
const undoableAiDraft = /* #__PURE__ */ invertedEffects.of((transaction) =>
  transaction.effects.some((effect) => effect.is(setAiDraft))
    ? [setAiDraft.of(transaction.startState.field(aiDraftField))]
    : [],
);

/**
 * Tells how the user wrote the formula. An AI formula that Run only formats stays
 * `ai_generated`. A formula that the user writes after they erase the AI formula, or over
 * a selection of all its text, is `manual`.
 */
export function useExpressionOrigin() {
  const [origin] = useState(createExpressionOrigin);
  return origin;
}

function createExpressionOrigin() {
  let current: AiDraft | null = null;
  // an answer that the editor doesn't show yet
  let incoming: AiDraft | null = null;

  const originExtension: Extension = [
    aiDraftField.init(() => current),
    undoableAiDraft,
    EditorState.transactionExtender.of((transaction) => {
      const isFromHistory =
        transaction.isUserEvent("undo") || transaction.isUserEvent("redo");
      if (!transaction.docChanged || isFromHistory) {
        return null;
      }
      const previous = transaction.startState.field(aiDraftField);
      const draft = getNextAiDraft(incoming ?? previous, transaction);
      return draft !== previous ? { effects: setAiDraft.of(draft) } : null;
    }),
    EditorView.updateListener.of(({ docChanged, state }) => {
      if (docChanged) {
        current = state.field(aiDraftField);
        incoming = null;
      }
    }),
  ];

  return {
    originExtension,
    startFromAi: (source: string) => {
      incoming = {
        expression: { source, formula: null },
        isReplaced: false,
        wrapDepth: 0,
      };
    },
    setFormatted: (source: string, formula: string) => {
      const expression = (incoming ?? current)?.expression;
      if (expression?.source === source) {
        expression.formula = formula;
      }
    },
    getOrigin: (formula: string): CustomExpressionOrigin => {
      const draft = incoming ?? current;
      if (draft === null) {
        return "manual";
      }
      if (draft.expression.formula === formula) {
        return "ai_generated";
      }
      return draft.isReplaced ? "manual" : "ai_edited";
    },
  };
}

/**
 * Returns the same draft unless the change replaces all its text. A completion can do that
 * in a short formula too, but it is an edit, so only a change over a selection counts.
 *
 * A bracket typed over that selection wraps the text, and the next character replaces it.
 */
function getNextAiDraft(draft: AiDraft | null, transaction: Transaction) {
  if (draft === null || draft.isReplaced) {
    return draft;
  }
  if (transaction.newDoc.length === 0) {
    return { ...draft, isReplaced: true };
  }
  const { doc, selection } = transaction.startState;
  const from = draft.wrapDepth;
  const to = doc.length - draft.wrapDepth;
  const isAllSelected =
    selection.main.from === from && selection.main.to === to;
  // a snippet from the list has no user event, but it is an undo step of its own
  const isUserInput =
    transaction.isUserEvent("input") ||
    transaction.annotation(isolateHistory) === "before";
  if (!isAllSelected || !isUserInput) {
    return draft.wrapDepth === 0 ? draft : { ...draft, wrapDepth: 0 };
  }
  let isReplaced = false;
  transaction.changes.iterChangedRanges((changedFrom, changedTo) => {
    isReplaced ||= changedFrom <= from && changedTo >= to;
  });
  return { ...draft, isReplaced, wrapDepth: draft.wrapDepth + 1 };
}
