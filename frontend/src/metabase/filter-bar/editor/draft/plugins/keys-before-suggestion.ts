import { type Editor, Extension } from "@tiptap/core";
import { NodeSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { isPillNode } from "../../nodes/types";
import { commitDraft, editPill } from "../actions";
import { setDraftValues } from "../layout";
import { hasOpenQuote } from "../parse-values";
import {
  findDraftAt,
  getCaretInput,
  getCompleteParts,
  getInputRange,
  readDraft,
} from "../read";

import { finishPartEdit } from "./keys";

const editSelectedPill = (editor: Editor) => {
  const { selection } = editor.state;
  return (
    selection instanceof NodeSelection &&
    isPillNode(selection.node) &&
    editPill(editor, selection.from)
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

const advanceValues = (editor: Editor, key: "," | "Tab") => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (!draft) {
    return false;
  }
  const draftState = readDraft(draft);
  const parts =
    draftState.step === "value" ? getCompleteParts(draftState) : null;
  if (!parts) {
    return false;
  }
  const commit = () => commitDraft(editor, draft);
  const isTab = key === "Tab";
  const isMulti = parts.operator.valueKind === "multi";
  if (isMulti && !isTab && hasOpenQuote(draftState.text)) {
    return false;
  }
  const hasText = draftState.text.trim() !== "";
  return match(parts.operator.valueKind)
    .with("multi", () =>
      isTab && !hasText
        ? commit()
        : setDraftValues(editor, draft, parts.values),
    )
    .with("range", () => moveToNextInput(editor) || commit())
    .otherwise(() => isTab && commit());
};

// Keyboard shortcuts that apply *before* the suggestions extension
export const createDraftKeysBeforeSuggestion = () =>
  Extension.create({
    name: "draftKeysBeforeSuggestion",
    priority: 1160,
    addKeyboardShortcuts: () => ({
      Enter: ({ editor }) => {
        const draft = findDraftAt(editor.state.selection.$from);
        const isValueStep = draft && readDraft(draft).step === "value";
        return isValueStep
          ? commitDraft(editor, draft)
          : editSelectedPill(editor);
      },
      ArrowDown: ({ editor }) => editSelectedPill(editor),
      Escape: ({ editor }) => {
        const draft = findDraftAt(editor.state.selection.$from);
        return draft ? finishPartEdit(editor, draft) : editor.commands.blur();
      },
      Backspace: ({ editor }) => removeLastValue(editor),
      ",": ({ editor }) => advanceValues(editor, ","),
      Tab: ({ editor }) => advanceValues(editor, "Tab"),
    }),
  });
