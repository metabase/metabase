import { type Editor, Extension } from "@tiptap/core";
import type { ResolvedPos } from "@tiptap/pm/model";
import { type EditorState, Plugin, TextSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { removeDraft } from "../actions";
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

const tabToPart = (editor: Editor, isBackward: boolean) => {
  const caret = getCaretInput(editor);
  if (!caret) {
    return false;
  }
  const field = caret.inputs[caret.index + (isBackward ? -1 : 1)];
  if (field) {
    return editor.commands.setTextSelection(field.to);
  }
  const step = getNextStep(readDraft(caret.draft), isBackward);
  if (!step) {
    return false;
  }
  return placeDraftInput(editor, caret.draft, readDraft(caret.draft), step);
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
  const { step, column } = readDraft(draft);
  if (step === "value") {
    return placeDraftInput(
      editor,
      draft,
      { column, operator: null, values: [] },
      "operator",
    );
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
  const transaction = removeDraft(editor, editor.state.tr, draft, "rollback");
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
  const step = getNextStep(readDraft(draft), isBackward);
  return (
    step !== null && placeDraftInput(editor, draft, readDraft(draft), step)
  );
};

/** Where the caret can go in the draft at `$pos`: the start of its first input and the end of its last */
const getDraftCaretBounds = ($pos: ResolvedPos) => {
  const draft = findDraftAt($pos);
  const inputs = draft ? getInputs(draft) : [];
  const first = inputs.at(0);
  const last = inputs.at(-1);
  return first && last ? { start: first.from, end: last.to } : null;
};

const moveCaretInDraft = (editor: Editor, edge: "start" | "end") => {
  const bounds = getDraftCaretBounds(editor.state.selection.$head);
  return bounds !== null && editor.commands.setTextSelection(bounds[edge]);
};

/** Consumes arrow presses that would move the caret out of the draft */
const keepCaretInDraft = ({ selection }: EditorState, event: KeyboardEvent) => {
  const bounds = getDraftCaretBounds(selection.$head);
  if (!bounds) {
    return false;
  }
  // allow collapsing selection ending on draft edge by pressing arrow
  const isCollapsingSelection =
    !selection.empty &&
    !event.shiftKey &&
    !event.altKey &&
    !event.ctrlKey &&
    !event.metaKey;
  return match(event.key)
    .with("ArrowUp", "ArrowDown", () => true)
    .with(
      "ArrowLeft",
      () => !isCollapsingSelection && selection.head <= bounds.start,
    )
    .with(
      "ArrowRight",
      () => !isCollapsingSelection && selection.head >= bounds.end,
    )
    .otherwise(() => false);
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
      Home: ({ editor }) => moveCaretInDraft(editor, "start"),
      End: ({ editor }) => moveCaretInDraft(editor, "end"),
      "Meta-ArrowLeft": ({ editor }) => moveCaretInDraft(editor, "start"),
      "Meta-ArrowRight": ({ editor }) => moveCaretInDraft(editor, "end"),
    }),
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          handleKeyDown: (view, event) => keepCaretInDraft(view.state, event),
        },
      }),
    ],
  });
