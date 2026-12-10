import {
  type Completion,
  snippet,
  startCompletion,
} from "@codemirror/autocomplete";
import { isolateHistory } from "@codemirror/commands";
import {
  type EditorState,
  type Extension,
  Prec,
  type Range,
  StateEffect,
  StateField,
  type Transaction,
} from "@codemirror/state";
import { Decoration, type DecorationSet, EditorView } from "@codemirror/view";

import type * as Lib from "metabase-lib";

import { tokenAtPos } from "../position";
import { IDENTIFIER } from "../pratt";

import { argumentsSnippet } from "./signature";

const addPlaceholders =
  /* #__PURE__ */ StateEffect.define<Range<Decoration>[]>();

const placeholderMark = /* #__PURE__ */ Decoration.mark({
  class: "cm-argument-placeholder",
});

/**
 * True when a change from `from` to `to` edits the text of a mark, not only the text next to it,
 * like a space typed before an argument name.
 */
function editsInside(
  markFrom: number,
  markTo: number,
  from: number,
  to: number,
) {
  if (from === to) {
    return markFrom < from && from < markTo;
  }
  return from < markTo && to > markFrom;
}

/**
 * The argument names that a function snippet inserts, until the user changes them. CodeMirror's
 * own snippet fields keep tracking the text typed into them, so they can't tell an untouched
 * argument from a filled one.
 */
const placeholders = /* #__PURE__ */ StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update(value, transaction) {
    let marks = value;
    transaction.changes.iterChangedRanges((from, to) => {
      marks = marks.update({
        filter: (markFrom, markTo) => !editsInside(markFrom, markTo, from, to),
        filterFrom: from,
        filterTo: to,
      });
    });
    marks = marks.map(transaction.changes);
    for (const effect of transaction.effects) {
      if (effect.is(addPlaceholders)) {
        marks = marks.update({ add: effect.value, sort: true });
      }
    }
    return marks;
  },
  provide: (field) => EditorView.decorations.from(field),
});

/** Marks the fields of `template`, a snippet inserted at `from`, as placeholders. */
function markPlaceholders(view: EditorView, template: string, from: number) {
  const ranges: Range<Decoration>[] = [];
  let offset = from;
  for (const [, text, name] of template.matchAll(
    /([^$]*)(?:\$\{([^}]*)\})?/g,
  )) {
    offset += text.length;
    if (name) {
      ranges.push(placeholderMark.range(offset, offset + name.length));
      offset += name.length;
    }
  }
  if (ranges.length > 0) {
    view.dispatch({ effects: addPlaceholders.of(ranges) });
  }
}

/** A snippet completion that also marks its fields as placeholders. */
export function withPlaceholders<T extends Completion>(
  completion: T,
  template: string,
): T {
  const { apply } = completion;
  if (typeof apply !== "function") {
    return completion;
  }
  return {
    ...completion,
    apply(view, completion, from, to) {
      apply(view, completion, from, to);
      markPlaceholders(view, template, from);
    },
  };
}

function insertWithPlaceholders(
  view: EditorView,
  template: string,
  from: number,
  to: number,
) {
  // Its own undo step, so that undo keeps the function name typed before it.
  const dispatch = (transaction: Transaction) =>
    view.dispatch({
      changes: transaction.changes,
      selection: transaction.selection,
      effects: transaction.effects,
      scrollIntoView: true,
      annotations: isolateHistory.of("before"),
    });
  snippet(template)({ state: view.state, dispatch }, null, from, to);
  markPlaceholders(view, template, from);
}

/** The placeholder that starts at `pos`, if the user hasn't changed it yet. */
export function getPlaceholderAt(state: EditorState, pos: number) {
  const found: { from: number; to: number }[] = [];
  state.field(placeholders, false)?.between(pos, pos, (from, to) => {
    if (from === pos) {
      found.push({ from, to });
    }
  });
  return found.at(0);
}

/** True when the selection is exactly a placeholder that the user hasn't changed yet. */
export function isOnPlaceholder(state: EditorState) {
  const { from, to } = state.selection.main;
  if (from === to) {
    return false;
  }
  let isPlaceholder = false;
  state.field(placeholders, false)?.between(from, to, (markFrom, markTo) => {
    if (markFrom === from && markTo === to) {
      isPlaceholder = true;
      return false;
    }
  });
  return isPlaceholder;
}

/**
 * Opens the suggestions when a placeholder gets selected: after a function is inserted, and when
 * Tab moves to its next argument.
 */
const openOnPlaceholders = /* #__PURE__ */ EditorView.updateListener.of(
  (update) => {
    const hasMarksChanged =
      update.startState.field(placeholders, false) !==
      update.state.field(placeholders, false);
    if (
      (update.selectionSet || hasMarksChanged) &&
      isOnPlaceholder(update.state)
    ) {
      startCompletion(update.view);
    }
  },
);

const FUNCTION_NAME_BEFORE_CURSOR = /[A-Za-z_]\w*$/;
const CAN_INSERT_ARGUMENTS_BEFORE = /^[ \t]*($|[\n),])/;

/**
 * Typing `(` right after the name of a function inserts its arguments as placeholders, as if
 * the function had been picked from the suggestions.
 */
function argumentsOnOpeningParenthesis(
  getClause: (name: string) => Lib.MBQLClauseFunctionConfig | undefined,
) {
  return Prec.highest(
    EditorView.inputHandler.of((view, from, to, text) => {
      const { state } = view;
      const isPlainInput =
        text === "(" &&
        from === to &&
        !view.composing &&
        state.selection.ranges.length === 1;
      if (!isPlainInput) {
        return false;
      }
      const source = state.doc.toString();
      const token = tokenAtPos(source, from);
      const isAfterName = token?.type === IDENTIFIER && token.end === from;
      if (!isAfterName || !CAN_INSERT_ARGUMENTS_BEFORE.test(source.slice(to))) {
        return false;
      }
      const name = FUNCTION_NAME_BEFORE_CURSOR.exec(token.text)?.[0];
      const clause = name != null ? getClause(name) : undefined;
      const template = clause != null ? argumentsSnippet(clause) : null;
      if (template == null || !template.includes("${")) {
        return false;
      }
      insertWithPlaceholders(view, template, from, to);
      return true;
    }),
  );
}

/** Argument placeholders of the inserted functions, and how they behave while typing. */
export function argumentPlaceholders(
  getClause: (name: string) => Lib.MBQLClauseFunctionConfig | undefined,
): Extension {
  return [
    placeholders,
    openOnPlaceholders,
    argumentsOnOpeningParenthesis(getClause),
  ];
}
