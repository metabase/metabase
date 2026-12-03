import { type Editor, Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import type { ExtensionContext } from "../../extensions";
import { getPillToken } from "../../nodes/nodes";
import { isPillNode } from "../../nodes/types";
import {
  advanceValues,
  commitDraft,
  editPill,
  editSelectedPill,
  removeLastValue,
} from "../actions";
import { getClickedField, getClickedPart } from "../clicked-field";
import { placeCaretInField } from "../layout";
import { findDraftAt, readDraft } from "../read";

import { finishPartEdit } from "./keys";

const finishPartEditAtCaret = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  return draft ? finishPartEdit(editor, draft) : false;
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
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          props: {
            handleClickOn: (_, __, node, nodePos, event) => {
              const token = isPillNode(node) ? getPillToken<F>(node) : null;
              const isOpaque = token !== null && token.content.type !== "parts";
              const part = getClickedPart(event);
              const isPartClick = token !== null && part !== null;
              if (!isOpaque && !isPartClick) {
                return false;
              }
              const field = getClickedField(event);
              editPill(context, editor, nodePos, part ?? "value");
              if (field !== null) {
                placeCaretInField(editor, field);
              }
              return true;
            },
          },
        }),
      ];
    },
  });
