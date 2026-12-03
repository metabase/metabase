import { type Editor, Extension } from "@tiptap/core";
import { NodeSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import type { ExtensionContext } from "../../extensions";
import { isPillNode } from "../../nodes/types";
import { commitDraft, editPill, getValueStep } from "../actions";
import { setDraftValues } from "../layout";
import { findDraftAt, getCaretInput, getInputRange, readDraft } from "../read";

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

const removeLastValue = (editor: Editor) => {
  const { selection } = editor.state;
  const draft = findDraftAt(selection.$from);
  if (!draft) {
    return false;
  }
  const { valuesPart, step, text, values } = readDraft(draft);
  const isAtInputStart =
    selection.empty && selection.from === getInputRange(draft).from;
  if (!isAtInputStart || step !== "value" || !valuesPart) {
    return false;
  }
  if (text !== "") {
    return true;
  }
  return setDraftValues(editor, draft, values.slice(0, -1));
};

const moveToNextInput = (editor: Editor) => {
  const caret = getCaretInput(editor);
  const next = caret ? caret.inputs[caret.index + 1] : undefined;
  return next ? editor.commands.setTextSelection(next.to) : false;
};

const advanceValues = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  key: "," | "Tab",
) => {
  const draft = findDraftAt(editor.state.selection.$from);
  const step = draft ? getValueStep(readDraft(draft)) : null;
  if (!draft || !step) {
    return false;
  }
  const commit = () => commitDraft(context, editor, draft);
  const isTab = key === "Tab";
  const hasText = readDraft(draft).text.trim() !== "";
  return match(step.operator.valueKind)
    .with("multi", () =>
      isTab && !hasText ? commit() : setDraftValues(editor, draft, step.values),
    )
    .with("range", () => moveToNextInput(editor) || commit())
    .otherwise(() => isTab && commit());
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
