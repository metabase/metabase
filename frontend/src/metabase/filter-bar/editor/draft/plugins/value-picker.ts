import { type Editor, Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import type { ExtensionContext } from "../../extensions";
import { getCaretInput, readDraft } from "../read";
import type { ValuePickerInfo } from "../types";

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
    targetStage: column.targetStage,
    parts: { column: column.column, operator: operator.operator, values },
    query: texts[caret.index] ?? "",
    inputIndex: caret.index,
  };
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
            update: () =>
              context.onValuePickerChange(
                editor.isFocused ? readValuePickerInfo(editor) : null,
              ),
            destroy: () => context.onValuePickerChange(null),
          }),
          props: {
            handleKeyDown: (_view, event) =>
              !event.isComposing &&
              readValuePickerInfo(editor) !== null &&
              context.onPopoverKeyDown(event),
          },
        }),
      ];
    },
  });
