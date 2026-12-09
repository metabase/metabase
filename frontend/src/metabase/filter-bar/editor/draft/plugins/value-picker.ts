import { type Editor, Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import type { ExtensionContext } from "../../extensions";
import { findDraftAt, getCaretInput, readDraft } from "../read";
import type { ValuePickerInfo } from "../types";

import { abandonDraft } from "./lifecycle";

const readValuePickerInfo = (editor: Editor): ValuePickerInfo | null => {
  const caret = getCaretInput(editor);
  if (!caret) {
    return null;
  }
  const { step, column, operator, values, texts } = readDraft(caret.draft);
  const hasValues = operator?.operator.valueKind !== "none";
  if (step !== "value" || !column || !operator || !hasValues) {
    return null;
  }
  return {
    targetTree: column.targetTree,
    parts: { column: column.column, operator: operator.operator, values },
    query: texts[caret.index] ?? "",
    inputIndex: caret.index,
  };
};

export const hasFocusedValuePicker = (editor: Editor) => {
  const info = readValuePickerInfo(editor);
  return info?.parts.operator.valueKind === "picker";
};

export const dismissValuePicker = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    editor.view.dispatch(abandonDraft(editor.state.tr, draft));
  }
};

/** Forwards keystrokes and editor state to the value picker */
export const createDraftValuePicker = <F>(context: ExtensionContext<F>) =>
  Extension.create({
    name: "draftValuePicker",
    priority: 1170,
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          view: () => ({
            update: () => {
              const info = readValuePickerInfo(editor);
              const isVisible =
                editor.isFocused || info?.parts.operator.valueKind === "picker";
              context.onValuePickerChange(isVisible ? info : null);
            },
            destroy: () => context.onValuePickerChange(null),
          }),
          props: {
            handleKeyDown: (_view, event) =>
              !event.isComposing &&
              readValuePickerInfo(editor) !== null &&
              context.onPopoverKeyDown(event),
            // the value is edited in the picker; the input only holds the caret
            handleTextInput: () => hasFocusedValuePicker(editor),
          },
        }),
      ];
    },
  });
