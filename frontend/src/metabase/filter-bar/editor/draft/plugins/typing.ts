import { type Editor, Extension, InputRule, type Range } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";
import type { EditorView } from "@tiptap/pm/view";

import { PAREN_TEXT } from "../../../model";
import { insertBoolOp } from "../../commands";
import { insertDraftWithText } from "../layout";
import { findDraftAt, findLooseTextAt, getDraftRange, hasParts } from "../read";

const createBoolOpRule = () =>
  new InputRule({
    find: /^(and|or) $/i,
    handler: ({ state, chain, match }) => {
      const draft = findDraftAt(state.selection.$from);
      if (!draft || hasParts(draft.node)) {
        return null;
      }
      const type = match[1].toLowerCase() === "or" ? "or" : "and";
      insertBoolOp({ chain, state, range: getDraftRange(draft) }, type);
    },
  });

const replaceWithDraft = (editor: Editor, range: Range, text: string) => {
  // handled by parens plugin
  if (Object.values(PAREN_TEXT).includes(text)) {
    return false;
  }
  insertDraftWithText(editor, range, text);
  return true;
};

const wrapOnCompositioned = (editor: Editor) => {
  // Korean IMEs start the next composition as soon as one ends
  if (editor.isDestroyed || editor.view.composing) {
    return;
  }
  const { doc, selection } = editor.state;
  const range = findLooseTextAt(selection.$head);
  if (!range) {
    return;
  }
  const text = doc.textBetween(range.from, range.to);
  if (text.trim() === "") {
    editor.view.dispatch(editor.state.tr.delete(range.from, range.to));
  } else {
    replaceWithDraft(editor, range, text);
  }
};

const handleTextInput = (
  editor: Editor,
  view: EditorView,
  { from, to }: Range,
  text: string,
) => {
  // For IME, delay draft insertion until composition ends to avoid breaking
  // up composed text
  if (view.composing || findDraftAt(view.state.selection.$from)) {
    return false;
  }
  if (text.trim() === "") {
    return true;
  }
  return replaceWithDraft(editor, { from, to }, text);
};

const createTyping = (editor: Editor) =>
  new Plugin({
    props: {
      handleTextInput: (view, from, to, text) =>
        handleTextInput(editor, view, { from, to }, text),
      handlePaste: (view, _event, slice) =>
        handleTextInput(
          editor,
          view,
          view.state.selection,
          slice.content.textBetween(0, slice.content.size),
        ),
      handleDOMEvents: {
        compositionend: () => {
          // ProseMirror reads the final composed text after this event
          setTimeout(() => wrapOnCompositioned(editor));
          return false;
        },
      },
    },
  });

/**
 * Typing or pasting outside a Draft starts one. Typing `and ` or `or ` into a Draft with
 * no parts yet turns it into a boolean operator.
 */
export const createDraftTyping = () =>
  Extension.create({
    name: "draftTyping",
    priority: 1100,
    addInputRules: () => [createBoolOpRule()],
    addProseMirrorPlugins() {
      return [createTyping(this.editor)];
    },
  });
