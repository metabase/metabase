import { type Editor, Extension } from "@tiptap/core";
import { TextSelection } from "@tiptap/pm/state";

import { isLockedPill } from "../../document";
import { getEditedPill } from "../../nodes/nodes";
import { exitDraft } from "../actions";
import { placeDraftInput } from "../layout";
import {
  findDraftAt,
  getCaretInput,
  getDraftRange,
  getInputRange,
  getInputs,
  hasParts,
  readDraft,
} from "../read";
import type { DraftPos, DraftState, DraftStep } from "../types";

/** Puts the edited part back and focuses the last part instead */
export const finishPartEdit = (editor: Editor, draft: DraftPos) => {
  const parts = readDraft(draft);
  const isAtDefaultStep = parts.step === parts.allowedSteps.at(-1);
  return (
    parts.edited !== null &&
    !isAtDefaultStep &&
    placeDraftInput(editor, draft, parts, null)
  );
};

const getNextStep = (
  { step, allowedSteps }: DraftState,
  isBackward: boolean,
): DraftStep | null => {
  const index = allowedSteps.indexOf(step);
  if (index < 0) {
    return null;
  }
  return allowedSteps[index + (isBackward ? -1 : 1)] ?? null;
};

const goToAdjacentStep = (
  editor: Editor,
  draft: DraftPos,
  step: DraftStep,
  isBackward: boolean,
) => {
  placeDraftInput(editor, draft, readDraft(draft), step);
  const placed = findDraftAt(editor.state.selection.$from);
  const inputs = placed ? getInputs(placed) : [];
  const input = isBackward ? inputs.at(-1) : inputs[0];
  return input ? editor.commands.setTextSelection(input.to) : true;
};

const isLockedDraft = (editor: Editor, draft: DraftPos) =>
  isLockedPill(editor, getEditedPill(draft.node), draft.pos);

const tabToPart = (editor: Editor, isBackward: boolean) => {
  const caret = getCaretInput(editor);
  if (!caret) {
    return false;
  }
  const field = caret.inputs[caret.index + (isBackward ? -1 : 1)];
  if (field) {
    return editor.commands.setTextSelection(field.to);
  }
  const step = getNextStep(
    readDraft(caret.draft, {
      isColumnLocked: isLockedDraft(editor, caret.draft),
    }),
    isBackward,
  );
  if (!step) {
    return false;
  }
  return goToAdjacentStep(editor, caret.draft, step, isBackward);
};

const removeEditedPart = (editor: Editor, draft: DraftPos) => {
  const { step, edited, column, text } = readDraft(draft);
  if (!edited) {
    return false;
  }
  if (text !== "") {
    return true;
  }
  const kept = step === "operator" ? column : null;
  return placeDraftInput(
    editor,
    draft,
    { column: kept, operator: null, values: [] },
    step,
  );
};

const removeLastPart = (editor: Editor) => {
  const caret = getCaretInput(editor);
  if (!caret || !caret.isAtStart) {
    return false;
  }
  const { draft, inputs, index } = caret;
  const previous = inputs[index - 1];
  if (previous) {
    return editor.commands.setTextSelection(previous.to);
  }
  if (!hasParts(draft.node)) {
    return false;
  }
  if (removeEditedPart(editor, draft)) {
    return true;
  }
  const isColumnLocked = isLockedDraft(editor, draft);
  const { step, column } = readDraft(draft, { isColumnLocked });
  if (step === "value") {
    return placeDraftInput(
      editor,
      draft,
      { column, operator: null, values: [] },
      "operator",
    );
  }
  if (isColumnLocked) {
    return true;
  }
  const input = getInputRange(draft);
  const part = draft.node.child(0);
  return editor.commands.deleteRange({
    from: input.from - 1 - part.nodeSize,
    to: input.from - 1,
  });
};

const keepRangeAnd = (editor: Editor) => {
  const caret = getCaretInput(editor);
  return Boolean(caret?.isAtEnd && !caret.isLast);
};

const escapeDraft = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (!draft) {
    return false;
  }
  if (finishPartEdit(editor, draft)) {
    return true;
  }
  const transaction = exitDraft(editor, editor.state.tr, draft, "rollback");
  const caret = transaction.mapping.map(getDraftRange(draft).to);
  editor.view.dispatch(
    transaction.setSelection(TextSelection.create(transaction.doc, caret)),
  );
  return true;
};

const moveByArrow = (editor: Editor, isBackward: boolean) => {
  const caret = getCaretInput(editor);
  const isAtInputEdge = isBackward ? caret?.isAtStart : caret?.isAtEnd;
  if (!caret || !isAtInputEdge) {
    return false;
  }
  const { draft, inputs, index, isFirst, isLast } = caret;
  const isAtDraftEdge = isBackward ? isFirst : isLast;
  if (!isAtDraftEdge) {
    const target = inputs[index + (isBackward ? -1 : 1)];
    return (
      target !== undefined &&
      editor.commands.setTextSelection(isBackward ? target.to : target.from)
    );
  }
  const step = getNextStep(
    readDraft(draft, { isColumnLocked: isLockedDraft(editor, draft) }),
    isBackward,
  );
  return step !== null && goToAdjacentStep(editor, draft, step, isBackward);
};

// Keyboard shortcuts that apply *after* the suggestions extension
export const createDraftKeys = () =>
  Extension.create({
    name: "draftKeys",
    priority: 1100,
    addKeyboardShortcuts: () => ({
      Escape: ({ editor }) => escapeDraft(editor),
      Backspace: ({ editor }) => removeLastPart(editor),
      Delete: ({ editor }) => keepRangeAnd(editor),
      Tab: ({ editor }) => tabToPart(editor, false),
      "Shift-Tab": ({ editor }) => tabToPart(editor, true),
      ArrowLeft: ({ editor }) => moveByArrow(editor, true),
      ArrowRight: ({ editor }) => moveByArrow(editor, false),
    }),
  });
