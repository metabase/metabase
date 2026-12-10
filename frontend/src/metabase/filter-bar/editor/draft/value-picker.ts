import type { Editor } from "@tiptap/core";

import type { ExtensionContext } from "../extensions";

import { commitDraft } from "./actions";
import { placeDraftInput, setDraftValues } from "./layout";
import { abandonDraft } from "./plugins/lifecycle";
import { findDraftAt, getCaretInput, readDraft } from "./read";
import type { ValuePickerInfo } from "./types";

export const readValuePickerInfo = (editor: Editor): ValuePickerInfo | null => {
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

/** Takes the draft from its values back to the operator, as Shift-Tab does */
export const returnToOperator = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    placeDraftInput(editor, draft, readDraft(draft), "operator");
  }
};

export const updateDraftValues = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  values: readonly unknown[],
  shouldCommit: boolean,
) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (!draft) {
    return;
  }
  setDraftValues(editor, draft, values);
  if (shouldCommit) {
    const updatedDraft = findDraftAt(editor.state.selection.$from);
    if (updatedDraft) {
      commitDraft(context, editor, updatedDraft);
    }
  }
};
