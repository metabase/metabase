import { clamp } from "@mantine/hooks";
import { Extension } from "@tiptap/core";
import {
  type EditorState,
  NodeSelection,
  Plugin,
  TextSelection,
  type Transaction,
} from "@tiptap/pm/state";

import { findDraftAt, getDraftRange, getInputRange, getInputs } from "../read";

const keepSelectionInDraft = (
  oldState: EditorState,
  state: EditorState,
): Transaction | null => {
  const previous = oldState.selection;
  const { selection } = state;
  if (selection.empty || selection instanceof NodeSelection) {
    return null;
  }
  const draft = findDraftAt(previous.$head);
  if (!draft) {
    return null;
  }
  const range = getDraftRange(draft);
  const isInDraft = selection.from > range.from && selection.to < range.to;
  if (isInDraft) {
    return null;
  }
  const input =
    getInputs(draft).find(
      ({ from, to }) => previous.head >= from && previous.head <= to,
    ) ?? getInputRange(draft);
  return state.tr.setSelection(
    TextSelection.create(
      state.doc,
      clamp(selection.anchor, input.from, input.to),
      clamp(selection.head, input.from, input.to),
    ),
  );
};

/**
 * Prevents selections that would extend beyond the draft,
 * and preferably clamps selection to a text field
 */
export const createDraftSelection = () =>
  Extension.create({
    name: "draftSelection",
    // Runs before the draft lifecycle, which would exit the draft the
    // selection left
    priority: 1200,
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: (transactions, oldState, state) => {
          const isSelectionOnly =
            transactions.some(({ selectionSet }) => selectionSet) &&
            oldState.doc === state.doc;
          return isSelectionOnly ? keepSelectionInDraft(oldState, state) : null;
        },
      }),
    ],
  });
