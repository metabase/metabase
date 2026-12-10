import {
  hasNextSnippetField,
  nextSnippetField,
} from "@codemirror/autocomplete";
import {
  type EditorState,
  type Extension,
  MapMode,
  Prec,
  StateEffect,
  StateField,
} from "@codemirror/state";
import { EditorView } from "@codemirror/view";

import { enclosingFunction } from "../position";
import { GROUP, GROUP_CLOSE, lexify } from "../pratt";

import { getPlaceholderAt, isOnPlaceholder } from "./placeholders";

type InputHandler = (
  view: EditorView,
  from: number,
  to: number,
  text: string,
) => boolean;

/** Runs before CodeMirror's bracket closing, only for plain typing of one character. */
function typingHandler(handler: InputHandler): Extension {
  return Prec.highest(
    EditorView.inputHandler.of((view, from, to, text) => {
      const isPlainTyping =
        !view.composing && view.state.selection.ranges.length === 1;
      return isPlainTyping && handler(view, from, to, text);
    }),
  );
}

const CLOSING_BRACKETS: Partial<Record<string, string>> = {
  "[": "]",
  "(": ")",
  '"': '"',
  "'": "'",
};

const addCloser = /* #__PURE__ */ StateEffect.define<number>();
const removeCloser = /* #__PURE__ */ StateEffect.define<number>();

/**
 * The positions of the closing brackets and quotes that replaced a placeholder. Typing the same
 * character there moves over it, like CodeMirror's bracket closing does with its own brackets.
 */
const insertedClosers = /* #__PURE__ */ StateField.define<readonly number[]>({
  create: () => [],
  update(positions, transaction) {
    const mapped = positions.flatMap((pos) => {
      const next = transaction.changes.mapPos(pos, 1, MapMode.TrackAfter);
      return next == null ? [] : [next];
    });
    const removed = transaction.effects.flatMap((effect) =>
      effect.is(removeCloser) ? [effect.value] : [],
    );
    const added = transaction.effects.flatMap((effect) =>
      effect.is(addCloser) ? [effect.value] : [],
    );
    return [...mapped.filter((pos) => !removed.includes(pos)), ...added];
  },
});

/**
 * A bracket or a quote typed on a placeholder replaces it. Otherwise, bracket closing would wrap
 * the argument name, as in `[text]`, and the name would then filter the column suggestions.
 */
const bracketReplacesPlaceholder = /* #__PURE__ */ typingHandler(
  (view, from, to, text) => {
    const closing = CLOSING_BRACKETS[text];
    if (closing == null || !isOnPlaceholder(view.state)) {
      return false;
    }
    view.dispatch({
      changes: { from, to, insert: text + closing },
      selection: { anchor: from + text.length },
      effects: addCloser.of(from + text.length),
      userEvent: "input.type",
    });
    return true;
  },
);

const typingMovesOverCloser = /* #__PURE__ */ typingHandler(
  (view, from, to, text) => {
    const { state } = view;
    const isOverCloser =
      from === to &&
      state.sliceDoc(from, from + text.length) === text &&
      state.field(insertedClosers).includes(from);
    if (!isOverCloser) {
      return false;
    }
    view.dispatch({
      selection: { anchor: from + text.length },
      effects: removeCloser.of(from),
      scrollIntoView: true,
      userEvent: "input.type",
    });
    return true;
  },
);

function hasBalancedParentheses(source: string) {
  const depth = lexify(source).reduce((depth, token) => {
    if (token.type === GROUP) {
      return depth + 1;
    }
    return token.type === GROUP_CLOSE ? depth - 1 : depth;
  }, 0);
  return depth === 0;
}

/**
 * `)` typed right before the `)` that ends the function around the cursor moves over it, when
 * every parenthesis is closed. Another `)` would only unbalance the formula.
 */
const typingMovesOverCallEnd = /* #__PURE__ */ typingHandler(
  (view, from, to, text) => {
    const { state } = view;
    if (text !== ")" || from !== to || state.sliceDoc(from, from + 1) !== ")") {
      return false;
    }
    const source = state.doc.toString();
    const fn = enclosingFunction(source, from);
    if (fn?.to !== from + 1 || !hasBalancedParentheses(source)) {
      return false;
    }
    view.dispatch({
      selection: { anchor: from + 1 },
      scrollIntoView: true,
      userEvent: "input.type",
    });
    return true;
  },
);

const NEXT_ARGUMENT = /^[ \t]*,[ \t]*/;

/**
 * A comma typed at the end of an argument selects the next argument when it's a placeholder,
 * instead of adding a comma before it.
 */
const commaMovesToPlaceholder = /* #__PURE__ */ typingHandler(
  (view, from, to, text) => {
    const { state } = view;
    if (text !== "," || from !== to) {
      return false;
    }
    const fn = enclosingFunction(state.doc.toString(), from);
    const separator = NEXT_ARGUMENT.exec(state.sliceDoc(from));
    if (fn?.arg?.to !== from || separator == null) {
      return false;
    }
    const placeholder = getPlaceholderAt(state, from + separator[0].length);
    if (placeholder == null) {
      return false;
    }
    // Keeps the snippet of the function, so that Tab still moves through its arguments.
    if (hasNextSnippetField(state) && nextSnippetField(view)) {
      return true;
    }
    view.dispatch({
      selection: { anchor: placeholder.from, head: placeholder.to },
      scrollIntoView: true,
    });
    return true;
  },
);

function isAfterSpace(state: EditorState) {
  const { from } = state.selection.main;
  return state.sliceDoc(from - 1, from) === " ";
}

/** A space typed on a placeholder after `, ` keeps it, so that `a, b` can be typed as usual. */
const spaceKeepsPlaceholder = /* #__PURE__ */ typingHandler(
  (view, _from, _to, text) =>
    text === " " && isOnPlaceholder(view.state) && isAfterSpace(view.state),
);

/** How typing brackets, quotes, commas and spaces fills the argument placeholders. */
export function placeholderTyping(): Extension {
  return [
    insertedClosers,
    bracketReplacesPlaceholder,
    typingMovesOverCloser,
    typingMovesOverCallEnd,
    commaMovesToPlaceholder,
    spaceKeepsPlaceholder,
  ];
}
