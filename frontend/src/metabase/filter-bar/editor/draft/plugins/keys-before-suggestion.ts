import { type Editor, Extension } from "@tiptap/core";
import { NodeSelection } from "@tiptap/pm/state";

import type { ExtensionContext } from "../../extensions";
import { isPillNode } from "../../nodes/types";
import {
  advanceValues,
  commitDraft,
  editPill,
  removeLastValue,
} from "../actions";
import { findDraftAt, readDraft } from "../read";

import { finishPartEdit } from "./keys";

const finishPartEditAtCaret = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  return draft ? finishPartEdit(editor, draft) : false;
};

const editSelectedPill = <F>(context: ExtensionContext<F>, editor: Editor) => {
  const { selection } = editor.state;
  return (
    selection instanceof NodeSelection &&
    isPillNode(selection.node) &&
    editPill(context, editor, selection.from)
  );
};

// Keyboard shortcuts that apply *before* the suggestions extension
export const createDraftKeysBeforeSuggestion = <F>(
  context: ExtensionContext<F>,
) =>
  Extension.create({
    name: "draftKeysBeforeSuggestion",
    priority: 1160,
    addKeyboardShortcuts: () => ({
      Enter: ({ editor }) => {
        const draft = findDraftAt(editor.state.selection.$from);
        const isValueStep = draft && readDraft(draft).step === "value";
        return isValueStep
          ? commitDraft(context, editor, draft)
          : editSelectedPill(context, editor);
      },
      ArrowDown: ({ editor }) => editSelectedPill(context, editor),
      Escape: ({ editor }) => finishPartEditAtCaret(editor),
      Backspace: ({ editor }) => removeLastValue(editor),
      ",": ({ editor }) => advanceValues(context, editor, ","),
      Tab: ({ editor }) => advanceValues(context, editor, "Tab"),
    }),
  });
