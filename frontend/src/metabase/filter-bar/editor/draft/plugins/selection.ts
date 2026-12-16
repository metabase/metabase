import { clamp } from "@mantine/hooks";
import { Extension } from "@tiptap/core";
import {
  type EditorState,
  NodeSelection,
  Plugin,
  TextSelection,
  type Transaction,
} from "@tiptap/pm/state";

import { findDraftAt, getInputRange, getInputs } from "../read";

const keepSelectionInInput = (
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
  const input =
    getInputs(draft).find(
      ({ from, to }) => previous.head >= from && previous.head <= to,
    ) ?? getInputRange(draft);
  const isInInput = selection.from >= input.from && selection.to <= input.to;
  if (isInInput) {
    return null;
  }
  return state.tr.setSelection(
    TextSelection.create(
      state.doc,
      clamp(selection.anchor, input.from, input.to),
      clamp(selection.head, input.from, input.to),
    ),
  );
};

/** Clamps selections that would extend beyond a draft's input to that input */
export const createDraftSelection = () =>
  Extension.create({
    name: "draftSelection",
    // before draft exit rules
    priority: 1200,
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: (transactions, oldState, state) => {
          const isSelectionOnly =
            transactions.some(({ selectionSet }) => selectionSet) &&
            oldState.doc === state.doc;
          return isSelectionOnly ? keepSelectionInInput(oldState, state) : null;
        },
      }),
    ],
  });
